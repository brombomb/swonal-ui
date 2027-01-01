package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SetTiming
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A kiosk set log records the load the set was lifted at (as captured at its release), not the dial at the
 * tap, which the lifter may have turned since for their next set; and the overload pill never offers a "+5"
 * that would lower the dial. Same harness as [RememberedSettingsRepositoryTest].
 */
class LoggedLiftWeightTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loggedSets = CopyOnWriteArrayList<JsonObject>()
    private val rotationWeights = CopyOnWriteArrayList<Double>()
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var tempDir: java.io.File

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
        tempDir = Files.createTempDirectory("swonal-logged-lift-test-").toFile()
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
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                when (obj["type"]?.jsonPrimitive?.content) {
                    "set_logged" -> loggedSets += obj["setLog"]!!.jsonObject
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
        try {
            localDaemon.stop()
            runCatching { repo.stop() }
            scope.cancel()
            mockDaemon.stop()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun frame(on: Boolean, reps: Int = 0, lb: Double, mode: String = "standard", pct: Int = 0, linkLost: Boolean = false) =
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(
                weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = mode, modifierPct = pct, linkLost = linkLost
            )
        )

    private fun telemetry() = repo.latestTelemetryFrame()

    /** Alex's remembered Free Lift settings on Bench, once every queued save has run. */
    private fun savedBench(): ExercisePref? = runBlocking {
        withTimeout(5_000) { repo.awaitRememberedSavesForTest() }
        repo.localEngine.getExercisePref("u-alex", BENCH, ExercisePref.SCOPE_FREE_LIFT)
    }

    /** Overload hint ready for Alex on Bench, read again from the history. */
    private fun awaitOverloadHint() {
        runBlocking { repo.refreshAppState() }
        awaitTrue("overload hint ready") { repo.uiStateFlow.value.overloadSuggestion?.ready == true }
    }

    /** A lift of [reps] at [lb] in [mode] / [pct], from weight on to its release. */
    private fun liftAndRelease(lb: Double, reps: Int, mode: String = "standard", pct: Int = 0) {
        frame(on = false, lb = lb, mode = mode, pct = pct)
        frame(on = true, lb = lb, mode = mode, pct = pct)
        frame(on = true, reps = reps, lb = lb, mode = mode, pct = pct)
        frame(on = false, lb = lb, mode = mode, pct = pct)
    }

    /** The lifter turns the dial (weight off) to [lb] in [mode] / [pct], and the board reports it. */
    private fun turnDial(lb: Double, mode: String = "standard", pct: Int = 0) {
        repo.setWeight(lb, mode, pct)
        frame(on = false, lb = lb, mode = mode, pct = pct)
    }

    /** Taps Complete & Log Set (with [reps], or the held count) and returns the set it logged, once the log finished. */
    private fun logSet(reps: Int? = null): JsonObject {
        val before = loggedSets.size
        val logFinished = CountDownLatch(1)
        repo.beforeLogSetFinishForTest = { logFinished.countDown() }
        repo.logCompletedSet(reps)
        assertTrue(logFinished.await(15, TimeUnit.SECONDS), "the log finished")
        repo.beforeLogSetFinishForTest = null
        awaitTrue("set_logged broadcast") { loggedSets.size == before + 1 }
        return loggedSets.last()
    }

    private fun JsonObject.weightLb() = this["weightLb"]!!.jsonPrimitive.double
    private fun JsonObject.mode() = this["mode"]!!.jsonPrimitive.content
    private fun JsonObject.modifierPct() = this["modifierPct"]!!.jsonPrimitive.int

    // --- The logged weight ---

    @Test
    fun `a set logged after the dial moved is logged at the weight, mode and percent it was lifted at`() {
        liftAndRelease(50.0, reps = 8, mode = "chains", pct = 20)
        // Setting up the next set before tapping Log
        turnDial(60.0)
        val set = logSet()
        assertEquals(8, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(50.0, set.weightLb())
        assertEquals("chains", set.mode())
        assertEquals(20, set.modifierPct())
        // The dial the lifter set stays, and memory has the same lift as the history
        assertEquals(60.0, telemetry().targetWeightLb)
        val pref = savedBench()
        assertEquals(50.0, pref?.weightLb)
        assertEquals("chains", pref?.mode)
        assertEquals(8, pref?.lastReps)

        // A further set logged with nothing lifted since (a count given by hand): no lift of its own, so
        // the dial's load, as before; the lift already logged is never logged again
        val next = logSet(reps = 5)
        assertEquals(60.0, next.weightLb())
        assertEquals("standard", next.mode())
        assertEquals(0, next.modifierPct())
    }

    @Test
    fun `a weight changed during the set is logged as it was lifted, not at the dial turned after it`() {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                // A goal above the reps done: the release doesn't log the set by itself, the tap does
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 2, targetReps = 10, targetWeightLb = 50.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 50.0)
        frame(on = true, reps = 3, lb = 50.0)
        // Raised under load, then the set finishes and is released at it
        repo.setWeight(55.0)
        frame(on = true, reps = 3, lb = 55.0)
        frame(on = true, reps = 8, lb = 55.0)
        frame(on = false, lb = 55.0)
        // Turned up again before Log
        turnDial(65.0)
        val set = logSet()
        assertEquals(1, loggedSets.size, "only the tap logged")
        assertEquals(8, set["repsCompleted"]!!.jsonPrimitive.int)
        // 3 at 50, 5 at 55: never 8 at 55
        assertEquals(50.0, set.weightLb())
        assertEquals(3 * 50.0 + 5 * 55.0, set["volumeLb"]!!.jsonPrimitive.double)
        assertEquals(BENCH, set["exerciseId"]!!.jsonPrimitive.content)
    }

    /** Seconds until the running countdown ends; 0 without one. */
    private fun restLeft(): Long =
        repo.localEngine.getSessionState().restTimerEndsAt?.let { (it - System.currentTimeMillis()) / 1000 } ?: 0

    private fun startBench(targetReps: Int, sets: Int = 2) {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = sets, targetReps = targetReps, targetWeightLb = 50.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
    }

    @Test
    fun `a routine set is saved with its times and the break the plan gave it`() {
        startBench(targetReps = 4)
        liftAndRelease(50.0, reps = 4)
        awaitTrue("first set logged") { loggedSets.size == 1 }
        awaitTrue("second set up") { repo.uiStateFlow.value.currentStepIdx == 1 }
        liftAndRelease(50.0, reps = 4)
        awaitTrue("second set logged") { loggedSets.size == 2 }
        val stored = runBlocking { repo.localEngine.db.getRecentSetLogsForExercise("u-alex", BENCH, 2) }.sortedBy { it.setNumber }
        assertNotNull(stored[0].timing?.workSec)
        assertNull(stored[0].timing?.breakKind, "nothing came before the first set")
        assertEquals(SetTiming.REST, stored[1].timing?.breakKind)
        assertEquals(60, stored[1].timing?.plannedBreakSec)
        assertNotNull(stored[1].timing?.breakSec)
    }

    @Test
    fun `setup time runs before the first set and in place of the rest before the next block`() {
        val item = WorkoutBlockItem(BENCH, sets = 1, targetReps = 4, targetWeightLb = 50.0)
        repo.addRestSeconds(10) // a rest from before the routine: the setup takes its place
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-setup", userId = "u-alex", name = "Setup",
                blocks = listOf(
                    WorkoutBlock(restSeconds = 45, items = listOf(item), setupSeconds = 90),
                    WorkoutBlock(restSeconds = 45, items = listOf(item), setupSeconds = 120)
                )
            )
        )
        awaitTrue("setup counts down") { restLeft() in 80..90 }
        assertTrue(repo.uiStateFlow.value.restIsSetup)
        repo.skipRestTimer()
        liftAndRelease(50.0, reps = 4)
        awaitTrue("next block's setup") { restLeft() in 110..120 }
        assertTrue(repo.uiStateFlow.value.restIsSetup)
        val stored = runBlocking { repo.localEngine.db.getRecentSetLogsForExercise("u-alex", BENCH, 1) }.single()
        assertEquals(SetTiming.SETUP, stored.timing?.breakKind)
        assertEquals(90, stored.timing?.plannedBreakSec)
        assertNotNull(stored.timing?.breakSec)
    }

    @Test
    fun `a workout started from a phone does not take over the break of the one before`() {
        liftAndRelease(50.0, reps = 4)
        awaitTrue("counted") { repo.setRepCountFlow.value == 4 }
        val started = runBlocking {
            val blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 1, targetReps = 4, targetWeightLb = 50.0))))
            repo.createSessionUnlessLoaded("u-alex", repo.localEngine.db.createTemplate("u-alex", "Phone", null, blocks).id)
        }
        assertTrue(started is SwonalRepository.RemoteStart.Created, "$started")
        runBlocking { repo.refreshAppState() }
        liftAndRelease(50.0, reps = 4)
        val id = logSet(reps = 4)["id"]!!.jsonPrimitive.content
        val stored = runBlocking { repo.localEngine.db.getRecentSetLogsForExercise("u-alex", BENCH, 5) }.single { it.id == id }
        assertNotNull(stored.timing?.workSec)
        assertNull(stored.timing?.breakSec)
    }

    /** A set logged from the web page on the set shown, as [com.swonal.kiosk.server.EmbeddedApiRouter] logs it. */
    private fun logFromWeb(sessionId: String, exerciseId: String = BENCH, routine: Boolean = true, whileSaving: () -> Unit = {}): SetTiming? {
        var timing: SetTiming? = null
        runBlocking {
            repo.logRemoteSet(sessionId, exerciseId, "u-alex", 1, companionRoutine = routine, onTiming = { timing = it }) { lifterId ->
                whileSaving()
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = exerciseId, setNumber = 1, mode = "standard", modifierPct = 0,
                    weightLb = 50.0, repsCompleted = 4, remote = true, timing = timing
                )
            }.getOrThrow()
        }
        return timing
    }

    @Test
    fun `a set logged from the web is timed, and another workout's first set has no break`() {
        fun start() = runBlocking {
            (repo.createSessionUnlessLoaded("u-alex", null) as SwonalRepository.RemoteStart.Created).session.id
                .also { repo.refreshAppState() }
        }
        val first = start()
        liftAndRelease(50.0, reps = 4)
        assertNotNull(logFromWeb(first)?.workSec)
        liftAndRelease(50.0, reps = 4)
        assertNotNull(logFromWeb(first)?.breakSec)
        // A routine run from the web: another exercise than the one shown here, then its next set
        liftAndRelease(50.0, reps = 4)
        assertNull(logFromWeb(first, ROW, routine = false), "a free lift of another exercise isn't this lift")
        assertNotNull(logFromWeb(first, ROW)?.workSec)
        assertNull(logFromWeb(first, ROW), "nothing lifted since")
        Thread.sleep(400)
        liftAndRelease(50.0, reps = 4)
        assertTrue((logFromWeb(first, ROW)?.breakSec ?: 9.0) in 0.3..2.0)
        // The next lift can start while a set still saves
        Thread.sleep(2_100)
        liftAndRelease(50.0, reps = 4)
        assertNotNull(logFromWeb(first, ROW, whileSaving = { Thread.sleep(400); liftAndRelease(50.0, reps = 4) })?.workSec)
        assertTrue((logFromWeb(first, ROW)?.breakSec ?: 9.0) in 0.3..2.0, "the break since the set that was saving")
        // The same lifter's next workout starts with its first set already lifted
        liftAndRelease(50.0, reps = 4)
        val timing = logFromWeb(start())
        assertNotNull(timing?.workSec)
        assertNull(timing?.breakSec)
        // Another workout starts, and its first lift, while a set of this one still saves
        val old = runBlocking { repo.localEngine.getSessionState().activeSessionId!! }
        var next = ""
        liftAndRelease(50.0, reps = 4)
        assertNotNull(logFromWeb(old, whileSaving = { next = start(); liftAndRelease(50.0, reps = 4) })?.workSec)
        val first2 = logFromWeb(next)
        assertNotNull(first2?.workSec)
        assertNull(first2?.breakSec, "the break belongs to the workout before")
    }

    @Test
    fun `a phone's routine starts its setup unless the rest timer is off`() {
        repo.startCompanionSetup(90)
        awaitTrue("setup counts down") { restLeft() in 80..90 }
        awaitTrue("shown as setup, without the rest's countdown sounds") { repo.uiStateFlow.value.restIsSetup }
        repo.skipRestTimer()
        awaitTrue("over") { !repo.uiStateFlow.value.restIsSetup }
        runBlocking { repo.localEngine.setRestTimerEnabled("u-alex", false) }
        repo.startCompanionSetup(90)
        Thread.sleep(300)
        assertTrue(restLeft() <= 0)
    }

    @Test
    fun `a zero setup time keeps the rest after the block before`() {
        val item = WorkoutBlockItem(BENCH, sets = 1, targetReps = 4, targetWeightLb = 50.0)
        val steps = Units.flattenTemplateBlocks(listOf(
            WorkoutBlock(restSeconds = 45, items = listOf(item)), WorkoutBlock(restSeconds = 30, items = listOf(item), setupSeconds = 0)
        ))
        assertEquals(listOf(45, 30), steps.map { it.restSeconds })
        assertEquals(0, steps[1].setupSeconds)
    }

    @Test
    fun `setup time replaces the rest after the last side of a one-side set, not the switch`() {
        val item = WorkoutBlockItem(BENCH, sets = 1, targetReps = 4, targetWeightLb = 50.0, perSide = true)
        val steps = Units.flattenTemplateBlocks(listOf(
            WorkoutBlock(restSeconds = 45, items = listOf(item)), WorkoutBlock(restSeconds = 30, items = listOf(item), setupSeconds = 90)
        ))
        assertEquals(listOf(10, 90, 10, 30), steps.map { it.restSeconds })
        assertEquals(listOf(0, 0, 90, 0), steps.map { it.setupSeconds })
    }

    @Test
    fun `a re-grip that counts nothing after the set leaves the set logged at the lift that counted`() {
        liftAndRelease(50.0, reps = 8)
        // Dialled up and the weight engaged to feel it, then let go with no rep: the held count is still the 8 at 50
        turnDial(60.0)
        frame(on = true, lb = 60.0)
        frame(on = false, lb = 60.0)
        // Corrected by hand on Log: history and memory both have the lift at 50 with the logged count
        val set = logSet(reps = 6)
        assertEquals(6, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(50.0, set.weightLb())
        assertEquals(6, savedBench()?.lastReps)
        assertEquals(50.0, savedBench()?.weightLb)
    }

    @Test
    fun `a set logged during a re-grip that has counted nothing yet is logged at the lift that counted`() {
        liftAndRelease(50.0, reps = 8)
        turnDial(60.0)
        // Gripped again at 60 and logged with the weight still on, before any rep of it
        frame(on = true, lb = 60.0)
        val set = logSet(reps = 6)
        assertEquals(6, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(50.0, set.weightLb())
        // Memory has the lift that counted, not the 60 in hand
        assertEquals(50.0, savedBench()?.weightLb)
        assertEquals(6, savedBench()?.lastReps)
    }

    @Test
    fun `a later lift whose rep replaced the count is not logged at the earlier lift, also once taken back and given again`() {
        liftAndRelease(50.0, reps = 8)
        turnDial(70.0)
        // The next lift at 70 counts a rep, which replaces the 8; it is taken back, the weight goes off
        // with 0 counted (nothing remembered at that release), and the rep is given back by hand
        frame(on = true, lb = 70.0)
        frame(on = true, reps = 1, lb = 70.0)
        assertTrue(repo.adjustSetReps(-1))
        frame(on = false, lb = 70.0)
        assertTrue(repo.adjustSetReps(+1))
        val set = logSet()
        // The rep is the 70 lb lift's: logged at the load shown, as with no released lift of its own
        assertEquals(1, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(70.0, set.weightLb())
        // Memory keeps the 50 lb lift as released, not with the later lift's rep
        assertEquals(50.0, savedBench()?.weightLb)
        assertEquals(8, savedBench()?.lastReps)
    }

    @Test
    fun `a rep counted between the log's snapshot and its count read is not logged at the earlier lift`() {
        liftAndRelease(50.0, reps = 8)
        turnDial(70.0)
        // Right after the log reads the lift (weight off then), the next lift at 70 counts its first rep,
        // so the count the log reads next is that lift's
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            frame(on = true, lb = 70.0)
            frame(on = true, reps = 1, lb = 70.0)
        }
        val set = logSet()
        assertEquals(1, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(70.0, set.weightLb())
        // Memory has the lift in hand with its rep, as history does
        assertEquals(70.0, savedBench()?.weightLb)
        assertEquals(1, savedBench()?.lastReps)
    }

    @Test
    fun `a rep counted after the log's snapshot at a load the snapshot didn't show is logged at that load`() {
        liftAndRelease(50.0, reps = 8)
        // The log reads the dial at 50; right after, the dial goes to 70 and the next lift counts its first
        // rep, so the count the log reads is that lift's, at 70
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            turnDial(70.0)
            frame(on = true, lb = 70.0)
            frame(on = true, reps = 1, lb = 70.0)
        }
        val set = logSet()
        assertEquals(1, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(70.0, set.weightLb())
        // Memory has the lift in hand with its rep, as history does
        assertEquals(70.0, savedBench()?.weightLb)
        assertEquals(1, savedBench()?.lastReps)
    }

    @Test
    fun `a lift started after a snapshot taken mid-lift is logged and remembered at its own load`() {
        // The log reads the lift in hand at 50 with 8 reps; right after, it is released, the dial goes to 70,
        // and the next lift counts its first rep before the log reads the count (that lift's)
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 50.0)
        frame(on = true, reps = 8, lb = 50.0)
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            frame(on = false, lb = 50.0)
            turnDial(70.0)
            frame(on = true, lb = 70.0)
            frame(on = true, reps = 1, lb = 70.0)
        }
        val set = logSet()
        assertEquals(1, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(70.0, set.weightLb())
        assertEquals(70.0, savedBench()?.weightLb)
        assertEquals(1, savedBench()?.lastReps)
    }

    @Test
    fun `a lift counted and released after the log's snapshot is logged at its own load, not the dial turned after it`() {
        liftAndRelease(50.0, reps = 8)
        // After the log reads the dial at 50: a lift at 70 in chains counts a rep and is released, and the
        // dial is turned to 80, all before the log reads the count (that lift's)
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            turnDial(70.0, mode = "chains", pct = 20)
            liftAndRelease(70.0, reps = 1, mode = "chains", pct = 20)
            turnDial(80.0)
        }
        val set = logSet()
        assertEquals(1, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(70.0, set.weightLb())
        assertEquals("chains", set.mode())
        assertEquals(20, set.modifierPct())
        // Memory has that lift with its rep, as history does
        val saved = savedBench()
        assertEquals(70.0, saved?.weightLb)
        assertEquals("chains", saved?.mode)
        assertEquals(20, saved?.modifierPct)
        assertEquals(1, saved?.lastReps)
    }

    @Test
    fun `a rep counted after a snapshot taken during a re-grip is logged at the lift in hand, not the earlier lift`() {
        liftAndRelease(50.0, reps = 8)
        turnDial(70.0)
        // Gripped again at 70: the log reads the lift with the weight on and nothing counted yet, then the
        // grip's first rep is counted before the log reads the count
        frame(on = true, lb = 70.0)
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            frame(on = true, reps = 1, lb = 70.0)
        }
        val set = logSet()
        assertEquals(1, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(70.0, set.weightLb())
        // Memory has the lift in hand with its rep, as history does
        assertEquals(70.0, savedBench()?.weightLb)
        assertEquals(1, savedBench()?.lastReps)
    }

    @Test
    fun `a release auto-log that waits for another log is logged at its own lift, not one released meanwhile`() {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 2, targetReps = 8, targetWeightLb = 50.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        // Another log (a partner's phone log, say) holds the set-log lock as the weight goes off at the goal
        val logSetMutex = SwonalRepository::class.java.getDeclaredField("logSetMutex")
            .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.sync.Mutex
        val busy = AtomicInteger(0)
        val retried = CountDownLatch(1)
        repo.onLogSetBusyForTest = { busy.incrementAndGet() }
        repo.afterLogSetBusyRetryForTest = { retried.countDown() }
        try {
            assertTrue(logSetMutex.tryLock())
            try {
                liftAndRelease(50.0, reps = 8)
                awaitTrue("the release's auto-log waits") { busy.get() >= 1 }
                // Meanwhile a longer lift at 70 counts a rep and is released
                turnDial(70.0)
                frame(on = true, lb = 70.0)
                Thread.sleep(600)
                frame(on = true, reps = 1, lb = 70.0)
                frame(on = false, lb = 70.0)
            } finally {
                logSetMutex.unlock()
            }
            assertTrue(retried.await(15, TimeUnit.SECONDS), "the auto-log ran")
        } finally {
            repo.onLogSetBusyForTest = null
            repo.afterLogSetBusyRetryForTest = null
        }
        awaitTrue("set_logged broadcast") { loggedSets.isNotEmpty() }
        val set = loggedSets.first()
        assertEquals(8, set["repsCompleted"]!!.jsonPrimitive.int)
        assertEquals(50.0, set.weightLb())
        val stored = runBlocking { repo.localEngine.db.getRecentSetLogsForExercise("u-alex", BENCH, 1) }.single()
        assertTrue(stored.timing!!.workSec!! < 0.5, "${stored.timing}")
    }

    @Test
    fun `a set ended since the release is not logged at that lift`() {
        liftAndRelease(50.0, reps = 8)
        // Reset Reps ends the set: the lift is not this set's any more
        repo.resetReps()
        turnDial(60.0)
        val set = logSet(reps = 6)
        assertEquals(60.0, set.weightLb())
        // Nor remembered with that set's reps: memory keeps the lift as released
        assertEquals(8, savedBench()?.lastReps)
        assertEquals(50.0, savedBench()?.weightLb)
        // Control: the same lift logged in its own set is logged at it (fails without the fix)
        liftAndRelease(45.0, reps = 7)
        turnDial(70.0)
        assertEquals(45.0, logSet().weightLb())
    }

    @Test
    fun `a Work-In partner with nothing remembered gets the weight the set was lifted at, in its mode`() {
        repo.setPartnerMode(true)
        runBlocking {
            repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
        }
        liftAndRelease(50.0, reps = 8, mode = "chains", pct = 20)
        turnDial(60.0)
        val set = logSet()
        assertEquals(50.0, set.weightLb())
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        // Sam has no PR and no Free Lift memory on Bench: the logged set's own weight, as the engine's rule says
        awaitTrue("rotation announced") { rotationWeights.isNotEmpty() }
        assertEquals(listOf(50.0), rotationWeights)
        awaitTrue("Sam's weight loaded") { telemetry().targetWeightLb == 50.0 }
        assertEquals("chains", telemetry().profileMode)
        assertEquals(20, telemetry().modifierPct)
    }

    @Test
    fun `a Work-In partner's load still owed after the log keeps the logged mode when only the mode was changed`() {
        repo.setPartnerMode(true)
        runBlocking {
            repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
        }
        liftAndRelease(50.0, reps = 8, mode = "chains", pct = 20)
        // Same weight in another mode, then the board link drops: the engine's send for Sam can't go out
        turnDial(50.0)
        frame(on = false, lb = 50.0, linkLost = true)
        val set = logSet()
        assertEquals("chains", set.mode())
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        // Owed until the link is back, though the weight shown is already Sam's 50 lb: in the logged mode and %
        awaitTrue("Sam's load owed in the logged mode") { repo.owedLoadForTest() == Triple(50.0, "chains", 20) }
        assertEquals("standard", telemetry().profileMode)
    }

    @Test
    fun `a Work-In partner gets the rotation weight in standard once experimental modes were turned off after the lift`() {
        repo.setPartnerMode(true)
        runBlocking {
            repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
        }
        assertTrue(repo.setExperimentalModesEnabled(true))
        liftAndRelease(50.0, reps = 8, mode = "bell_eccentric", pct = 20)
        // Turned off before Log: the opt-out moves the motor to standard, and the lifter sets up 60 lb
        assertTrue(repo.setExperimentalModesEnabled(false))
        awaitTrue("the opt-out moved the motor to standard") { telemetry().profileMode == "standard" }
        turnDial(60.0)
        // The engine's own send loads it: nothing is left owed for the log's follow-up
        val followUp = AtomicBoolean(false)
        repo.beforeFreeLiftPartnerSendForTest = { followUp.set(true) }
        val set = try {
            logSet()
        } finally {
            repo.beforeFreeLiftPartnerSendForTest = null
        }
        assertFalse(followUp.get(), "the engine's send was refused, so the follow-up sent it")
        // The set keeps the mode it was lifted in
        assertEquals(50.0, set.weightLb())
        assertEquals("bell_eccentric", set.mode())
        assertEquals(20, set.modifierPct())
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        // Sam's rotation weight goes out in standard, as an owed weight would, not refused as an experimental mode
        awaitTrue("rotation announced") { rotationWeights.isNotEmpty() }
        assertEquals(listOf(50.0), rotationWeights)
        awaitTrue("Sam's weight loaded in standard") {
            telemetry().let { it.targetWeightLb == 50.0 && it.profileMode == "standard" && it.modifierPct == 0 }
        }
        assertEquals(null, repo.owedLoadForTest())
    }

    @Test
    fun `a Work-In partner's follow-up send goes out in standard when experimental modes are turned off just before it`() {
        repo.setPartnerMode(true)
        runBlocking {
            repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
        }
        assertTrue(repo.setExperimentalModesEnabled(true))
        liftAndRelease(50.0, reps = 8, mode = "bell_eccentric", pct = 20)
        turnDial(60.0)
        // The engine's send for Sam finds the weight on (refused); it reads off again before the log's
        // follow-up, and experimental modes are turned off just before that send
        repo.localEngine.beforeWorkInPartnerWeightForTest = {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            frame(on = true, lb = 60.0)
        }
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            frame(on = false, lb = 60.0)
        }
        val hookRan = AtomicBoolean(false)
        repo.beforeFreeLiftPartnerSendForTest = {
            repo.beforeFreeLiftPartnerSendForTest = null
            assertTrue(repo.setExperimentalModesEnabled(false))
            hookRan.set(true)
        }
        val set = logSet()
        assertTrue(hookRan.get(), "the partner's weight was still owed")
        assertEquals("bell_eccentric", set.mode())
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        awaitTrue("Sam's weight loaded in standard") {
            telemetry().let { it.targetWeightLb == 50.0 && it.profileMode == "standard" && it.modifierPct == 0 }
        }
    }

    @Test
    fun `a routine's Work-In advance sends the partner's rotation weight in standard when experimental modes are turned off just before it`() {
        assertTrue(repo.setExperimentalModesEnabled(true))
        repo.setPartnerMode(true)
        // Two sets of the same step in an experimental mode: the advance carries the rotation weight
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(
                    WorkoutBlock(
                        items = listOf(
                            WorkoutBlockItem(BENCH, sets = 2, targetReps = 10, mode = "bell_eccentric", modifierPct = 20, targetWeightLb = 50.0)
                        )
                    )
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        liftAndRelease(50.0, reps = 8, mode = "bell_eccentric", pct = 20)
        turnDial(60.0)
        // The engine's send for Sam finds the weight on (refused); it reads off again before the advance,
        // and experimental modes are turned off just before it sends
        repo.localEngine.beforeWorkInPartnerWeightForTest = {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            frame(on = true, lb = 60.0)
        }
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            frame(on = false, lb = 60.0)
            assertTrue(repo.setExperimentalModesEnabled(false))
        }
        val set = logSet()
        assertEquals("bell_eccentric", set.mode())
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        awaitTrue("Sam's weight loaded in standard") {
            telemetry().let { it.targetWeightLb == 50.0 && it.profileMode == "standard" && it.modifierPct == 0 }
        }
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx, "advanced")
    }

    // --- The overload pill ---

    @Test
    fun `the overload pill never offers a +5 that would lower the dial, and its tap never lowers it`() {
        // 10 reps at 50 lb: ready for +5, from the weight lifted, not the dial turned to 60 before Log
        liftAndRelease(50.0, reps = 10)
        turnDial(60.0)
        assertEquals(50.0, logSet().weightLb())
        awaitOverloadHint()
        assertEquals(55.0, repo.uiStateFlow.value.overloadSuggestion!!.recommendedWeightLb)

        // The dial is already above it: no pill, and a tap (a pill left on screen) changes nothing
        assertFalse(repo.overloadPillOffered())
        assertEquals(MotorSend.REFUSED, repo.applyOverloadSuggestion())
        assertEquals(60.0, telemetry().targetWeightLb)

        // At it: nothing to add either
        turnDial(55.0)
        assertFalse(repo.overloadPillOffered())
        assertEquals(MotorSend.REFUSED, repo.applyOverloadSuggestion())
        assertEquals(55.0, telemetry().targetWeightLb)

        // Below it: offered, and the tap loads it in the mode shown (this harness has no daemon socket)
        turnDial(50.0, mode = "chains", pct = 20)
        assertTrue(repo.overloadPillOffered())
        assertEquals(MotorSend.NO_LINK, repo.applyOverloadSuggestion())
        assertEquals(55.0, telemetry().targetWeightLb)
        assertEquals("chains", telemetry().profileMode)
        assertEquals(20, telemetry().modifierPct)
    }

    @Test
    fun `the overload pill's tap is refused while the weight is on`() {
        liftAndRelease(50.0, reps = 10)
        logSet()
        awaitOverloadHint()
        assertTrue(repo.overloadPillOffered())
        frame(on = true, lb = 50.0)
        assertEquals(MotorSend.REFUSED, repo.applyOverloadSuggestion())
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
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

        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-sam", "name": "Sam", "avatarColor": "#F97316", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Arms", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()
    }
}
