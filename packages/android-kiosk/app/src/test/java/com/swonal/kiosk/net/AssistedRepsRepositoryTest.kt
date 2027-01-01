package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.AssistedRepTracker
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lighter reps as SwonalRepository runs them: frames carrying the motor's base weight feed the tracker,
 * a logged set saves only full-weight reps as its reps (the lighter ones apart), and Auto-Adjust counts
 * only full reps toward the rep goal, at the release and at the log. Same harness as
 * [AutoAdjustRepositoryTest]; the tracker reads a test clock (33 ms a frame).
 */
class AssistedRepsRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loggedSets = CopyOnWriteArrayList<JsonObject>()
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var tempDir: java.io.File
    @Volatile private var clockMs = 1_000L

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
        tempDir = Files.createTempDirectory("swonal-assisted-reps-test-").toFile()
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
        repo.assistedRepClockForTest = { clockMs }
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                if (obj["type"]?.jsonPrimitive?.content == "set_logged") loggedSets += obj["setLog"]!!.jsonObject
            }
        }
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExercise?.id)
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

    private fun frame(
        on: Boolean, reps: Int = 0, lb: Double = 20.0, mode: String = "burnout", base: Double? = null, spotted: Double? = null
    ) {
        clockMs += FRAME_MS
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(
                weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = mode,
                motorBaseWeightLb = if (on) base else null, spottedWeightLb = if (on) spotted else null
            )
        )
    }

    /**
     * One lift at [lb]: [full] reps at full weight, then [lighter] reps the motor lowered to [lighterLb],
     * released. With [fields] false the daemon sends no motor fields (an older daemon).
     */
    private fun lift(full: Int, lighter: Int, lb: Double = 20.0, lighterLb: Double = 14.0, fields: Boolean = true, release: Boolean = true) {
        fun base(value: Double) = if (fields) value else null
        var board = 0
        frame(on = false, lb = lb)
        repeat(SETTLE_FRAMES) { frame(on = true, lb = lb, base = base(lb)) }
        repeat(full + lighter) { i ->
            val repLb = if (i < full) lb else lighterLb
            repeat(4) { frame(on = true, reps = board, lb = lb, base = base(repLb)) }
            board++
            frame(on = true, reps = board, lb = lb, base = base(lb))
        }
        if (release) frame(on = false, lb = lb)
    }

    private fun savedPref(target: Int): ExercisePref? =
        runBlocking { repo.localEngine.getExercisePref("u-alex", BENCH, ExercisePref.routineScope(target)) }

    /** Every remembered row saved from now on (the release's and the log's). */
    private fun recordSaves(): CopyOnWriteArrayList<ExercisePref> =
        CopyOnWriteArrayList<ExercisePref>().also { saved -> repo.beforeRememberedSaveForTest = { saved += it } }

    /**
     * Both AUTO saves at rep goal [target] (the release's and the log's, so a wrong log save can't hide behind the
     * release's) count [lastReps], and the last one ([weightLb], when given) is the row saved.
     */
    private fun assertAutoSaves(saved: List<ExercisePref>, target: Int, lastReps: Int, weightLb: Double?) {
        val scope = ExercisePref.routineScope(target)
        awaitTrue("the release's and the log's AUTO saves") { saved.count { it.scope == scope } >= 2 }
        runBlocking { kotlinx.coroutines.withTimeout(5_000) { repo.awaitRememberedSavesForTest() } }
        repo.beforeRememberedSaveForTest = null
        val autoSaves = saved.filter { it.scope == scope }
        assertEquals(listOf(lastReps), autoSaves.map { it.lastReps }.distinct())
        if (weightLb != null) assertEquals(weightLb, autoSaves.last().weightLb)
        assertEquals(autoSaves.last().weightLb, savedPref(target)?.weightLb)
    }

    private fun autoAdjustOn() {
        repo.setAutoAdjustWeights(true)
        awaitTrue("Auto-Adjust saved") { runBlocking { repo.localEngine.getAutoAdjustWeights("u-alex") } }
    }

    /** An AUTO Burnout bench step at goal [targetReps]; no history, so the first-time weight, 20 lb. */
    private fun startBench(targetReps: Int) {
        autoAdjustOn()
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-assist", userId = "u-alex", name = "Assist",
                blocks = listOf(
                    WorkoutBlock(
                        items = listOf(
                            WorkoutBlockItem(BENCH, sets = 3, targetReps = targetReps, mode = "burnout", targetWeightLb = 45.0, autoWeight = true)
                        )
                    )
                )
            )
        )
        awaitTrue("first-time weight") { repo.latestTelemetryFrame().targetWeightLb == 20.0 }
    }

    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
    private fun JsonObject.double(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull

    @Test
    fun `goal 8, then 8 full and 20 Burnout reps save 8 reps + 20 lighter and keep the weight`() {
        startBench(targetReps = 8)
        val saved = recordSaves()
        lift(full = 8, lighter = 20)
        // 28 reps reach the goal: the weight-off auto-log logs them
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        val set = loggedSets.single()
        assertEquals(8, set.int("repsCompleted"))
        assertEquals(20, set.int("assistedReps"))
        assertEquals(280.0, set.double("assistedVolumeLb"))
        assertEquals(440.0, set.double("volumeLb"))
        assertAutoSaves(saved, target = 8, lastReps = 8, weightLb = 20.0)
    }

    @Test
    fun `goal 8, then 10 full and 5 Burnout reps add 10 percent`() {
        startBench(targetReps = 8)
        val saved = recordSaves()
        lift(full = 10, lighter = 5)
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(10, loggedSets.single().int("repsCompleted"))
        assertEquals(5, loggedSets.single().int("assistedReps"))
        assertAutoSaves(saved, target = 8, lastReps = 10, weightLb = 22.0)
    }

    private fun parts(set: JsonObject) = set["timing"]?.takeIf { it is JsonObject }?.jsonObject?.get("parts")?.takeIf { it is JsonArray }
        ?.jsonArray?.map { it.jsonObject.double("weightLb") to it.jsonObject.int("reps") }

    @Test
    fun `lighter reps before a weight change count at neither weight, and the full ones at their own`() {
        startBench(targetReps = 12)
        lift(full = 3, lighter = 2)
        lift(full = 4, lighter = 3, lb = 30.0, lighterLb = 20.0)
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        val set = loggedSets.single()
        assertEquals(listOf(7, 5), listOf(set.int("repsCompleted"), set.int("assistedReps")))
        assertEquals(listOf(20.0 to 3, 30.0 to 4), parts(set))
        assertEquals(20.0, set.double("weightLb"))
        assertEquals(3 * 20.0 + 4 * 30.0 + 2 * 14.0 + 3 * 20.0, set.double("volumeLb"))
    }

    @Test
    fun `a set whose reps after a weight change were all lightened is saved at the weight before it`() {
        startBench(targetReps = 6)
        lift(full = 4, lighter = 0)
        lift(full = 0, lighter = 2, lb = 30.0, lighterLb = 20.0)
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        val set = loggedSets.single()
        assertEquals(listOf(4, 2), listOf(set.int("repsCompleted"), set.int("assistedReps")))
        assertEquals(20.0, set.double("weightLb"), "never 4 at 30")
        assertEquals(4 * 20.0 + 2 * 20.0, set.double("volumeLb"))
        assertNull(parts(set))
    }

    @Test
    fun `a +1 tapped while a stale frame shows a lower count trims no lighter rep`() {
        startBench(targetReps = 30)
        lift(full = 8, lighter = 12, release = false)
        // A stale frame 15 reps behind; the lifter taps +1 (a full rep) meanwhile, then the count again
        frame(on = true, reps = 5, base = 20.0)
        assertTrue(repo.adjustSetReps(1))
        frame(on = true, reps = 20, base = 20.0)
        frame(on = false)
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(9, loggedSets.single().int("repsCompleted"))
        assertEquals(12, loggedSets.single().int("assistedReps"))
    }

    @Test
    fun `a set logged after the dial moved keeps its lighter reps apart, at the weight it was lifted at`() {
        startBench(targetReps = 30)
        val saved = recordSaves()
        // 28 reps miss the goal of 30: no auto-log at the release
        lift(full = 8, lighter = 20)
        // The lifter sets up the next set before tapping Log
        repo.setWeight(30.0, "burnout", 0)
        frame(on = false, lb = 30.0)
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        val set = loggedSets.single()
        // Logged at the 20 lb lifted, the lighter reps apart: 8 x 20 + 280, counted once
        assertEquals(20.0, set.double("weightLb"))
        assertEquals(8, set.int("repsCompleted"))
        assertEquals(20, set.int("assistedReps"))
        assertEquals(280.0, set.double("assistedVolumeLb"))
        assertEquals(440.0, set.double("volumeLb"))
        // Auto-Adjust counts the 8 full reps, from the 20 lb lifted (not the 30 lb dial), at the release and at the log
        assertAutoSaves(saved, target = 30, lastReps = 8, weightLb = null)
        assertTrue(savedPref(30)!!.weightLb < 20.0)
    }

    /**
     * Lifts set [n] ([full] full reps then [lighter] lighter ones at [lb]), which reaches the goal so the
     * weight-off auto-log logs it, and waits for the next step to load. The motor reads 99 lb just before
     * the step advances, so the wait sees the weight that step loads, not one left on from before.
     */
    private fun liftSetAndAwaitNextLoad(n: Int, full: Int, lighter: Int, lb: Double, lighterLb: Double, nextLb: Double) {
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            frame(on = false, lb = 99.0)
        }
        lift(full = full, lighter = lighter, lb = lb, lighterLb = lighterLb)
        awaitTrue("set $n logged") { loggedSets.size == n }
        awaitTrue("step $n") { repo.uiStateFlow.value.currentStepIdx == n }
        // The step advanced through the log that ran the hook, so the wait below sees the weight it loads
        assertNull(repo.beforeLogSetAdvanceForTest)
        awaitTrue("set ${n + 1} loads $nextLb lb") { repo.latestTelemetryFrame().targetWeightLb == nextLb }
    }

    @Test
    fun `First Set Only on, goal 8, then 8 full and 20 Burnout reps keep the weight, and set 2 adjusts nothing`() {
        assertTrue(repo.setAutoAdjustFirstSetOnly(true, "u-alex"))
        startBench(targetReps = 8)
        // Set 1: 28 reps, 8 at full weight: met, not beaten by 2, so set 2 loads the same 20 lb
        liftSetAndAwaitNextLoad(1, full = 8, lighter = 20, lb = 20.0, lighterLb = 14.0, nextLb = 20.0)
        assertEquals(8, loggedSets[0].int("repsCompleted"))
        assertEquals(20, loggedSets[0].int("assistedReps"))
        awaitTrue("AUTO weight saved") { savedPref(8)?.lastReps == 8 }
        assertEquals(20.0, savedPref(8)?.weightLb)
        // Set 2: 10 full reps would add 10% as a first set; as a later set it adjusts nothing, so set 3 loads 20 lb
        liftSetAndAwaitNextLoad(2, full = 10, lighter = 0, lb = 20.0, lighterLb = 14.0, nextLb = 20.0)
        assertEquals(10, loggedSets[1].int("repsCompleted"))
    }

    @Test
    fun `First Set Only on, goal 8, then 10 full and 5 Burnout reps add 10 percent once`() {
        assertTrue(repo.setAutoAdjustFirstSetOnly(true, "u-alex"))
        startBench(targetReps = 8)
        // Set 1: 10 full reps beat the goal by 2: +10%, loaded for set 2
        liftSetAndAwaitNextLoad(1, full = 10, lighter = 5, lb = 20.0, lighterLb = 14.0, nextLb = 22.0)
        assertEquals(10, loggedSets[0].int("repsCompleted"))
        assertEquals(5, loggedSets[0].int("assistedReps"))
        awaitTrue("AUTO weight saved") { savedPref(8)?.lastReps == 10 }
        assertEquals(22.0, savedPref(8)?.weightLb)
        // Set 2: 3 full + 20 Burnout would step the weight down as a first set; as a later set it keeps 22 lb for set 3
        liftSetAndAwaitNextLoad(2, full = 3, lighter = 20, lb = 22.0, lighterLb = 15.0, nextLb = 22.0)
        assertEquals(3, loggedSets[1].int("repsCompleted"))
        assertEquals(20, loggedSets[1].int("assistedReps"))
    }

    @Test
    fun `Spotter reps the motor reports as spotted are saved apart, at the weight lifted`() {
        startBench(targetReps = 8)
        // A daemon that keeps the base at the target and reports the help as spotted weight
        var board = 0
        frame(on = false, mode = "spotter")
        repeat(SETTLE_FRAMES) { frame(on = true, mode = "spotter", base = 20.0, spotted = 0.0) }
        repeat(12) { i ->
            val spotted = if (i < 8) 0.0 else 6.0
            repeat(4) { frame(on = true, reps = board, mode = "spotter", base = 20.0, spotted = spotted) }
            board++
            frame(on = true, reps = board, mode = "spotter", base = 20.0, spotted = 0.0)
        }
        assertEquals(AssistedRepTracker.Shown(8, 4, "spotter", true), repo.lighterRepsFlow.value)
        frame(on = false, mode = "spotter")
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(8, loggedSets.single().int("repsCompleted"))
        assertEquals(4, loggedSets.single().int("assistedReps"))
        assertEquals(56.0, loggedSets.single().double("assistedVolumeLb"))
        awaitTrue("AUTO weight saved") { savedPref(8)?.lastReps == 8 }
        assertEquals(20.0, savedPref(8)?.weightLb)
    }

    @Test
    fun `a weight-off auto-log that waits keeps its lighter reps when the lifter lifts again meanwhile`() {
        startBench(targetReps = 8)
        val saved = CopyOnWriteArrayList<ExercisePref>()
        repo.beforeRememberedSaveForTest = { saved += it }
        val logSetMutex = SwonalRepository::class.java.getDeclaredField("logSetMutex")
            .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.sync.Mutex
        val busy = AtomicInteger(0)
        val retried = AtomicBoolean(false)
        repo.onLogSetBusyForTest = { busy.incrementAndGet() }
        repo.afterLogSetBusyRetryForTest = { retried.set(true) }
        try {
            // Another log (a partner's phone log, say) holds the set-log lock as the weight goes off
            assertTrue(logSetMutex.tryLock())
            try {
                lift(full = 8, lighter = 2)
                awaitTrue("auto-log waiting") { busy.get() >= 1 }
                // Lifted again before it runs: that engagement's first rep (full) replaces the held count
                repeat(SETTLE_FRAMES) { frame(on = true, base = 20.0) }
                repeat(4) { frame(on = true, base = 20.0) }
                frame(on = true, reps = 1, base = 20.0)
                assertEquals(1, repo.setRepCountFlow.value)
            } finally {
                logSetMutex.unlock()
            }
            awaitTrue("auto-log retried") { retried.get() }
        } finally {
            repo.onLogSetBusyForTest = null
            repo.afterLogSetBusyRetryForTest = null
        }
        // The released 10 reps, split as they were counted: never saved as 10 full reps
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(8, loggedSets.single().int("repsCompleted"))
        assertEquals(2, loggedSets.single().int("assistedReps"))
        assertEquals(28.0, loggedSets.single().double("assistedVolumeLb"))
        // Auto-Adjust counts the 8 full reps at the release and at the log: no save steps the weight up
        runBlocking { kotlinx.coroutines.withTimeout(5_000) { repo.awaitRememberedSavesForTest() } }
        repo.beforeRememberedSaveForTest = null
        val autoSaves = saved.filter { it.scope == ExercisePref.routineScope(8) }
        assertTrue(autoSaves.size >= 2, "the release's and the log's AUTO saves")
        assertEquals(listOf(8), autoSaves.map { it.lastReps }.distinct())
        assertEquals(listOf(20.0), autoSaves.map { it.weightLb }.distinct())
    }

    @Test
    fun `an older daemon without the motor fields counts every rep as full, as before`() {
        startBench(targetReps = 8)
        lift(full = 8, lighter = 20, fields = false)
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(28, loggedSets.single().int("repsCompleted"))
        assertNull(loggedSets.single().int("assistedReps"))
        awaitTrue("AUTO weight saved") { savedPref(8)?.lastReps == 28 }
        assertEquals(22.0, savedPref(8)?.weightLb)
    }

    @Test
    fun `the release counts only full reps toward the goal before the set is logged`() {
        startBench(targetReps = 10)
        // 9 reps miss the goal of 10 (no auto-log); only 6 were full: missed by 4, -10%
        lift(full = 6, lighter = 3)
        awaitTrue("release saved") { savedPref(10)?.lastReps == 6 }
        assertEquals(18.0, savedPref(10)?.weightLb)
        assertEquals(emptyList<JsonObject>(), loggedSets.toList())
    }

    @Test
    fun `a rep added by hand is a full rep in the logged set`() {
        startBench(targetReps = 10)
        lift(full = 6, lighter = 3)
        assertEquals(true, repo.adjustSetReps(1))
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(7, loggedSets.single().int("repsCompleted"))
        assertEquals(3, loggedSets.single().int("assistedReps"))
        assertEquals(42.0, loggedSets.single().double("assistedVolumeLb"))
        // The logged save, not the release's (6 full reps): 7 full reps toward the goal
        awaitTrue("logged AUTO weight saved") { savedPref(10)?.lastReps == 7 }
    }

    @Test
    fun `a phone's log of the set counts the phone's reps as full`() {
        startBench(targetReps = 10)
        lift(full = 6, lighter = 3)
        awaitTrue("release saved") { savedPref(10)?.lastReps == 6 }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-alex", setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    mode = "burnout", weightLb = 20.0, repsCompleted = 9, remote = true
                )
            }.getOrThrow()
        }
        // Not measured on the phone: all 9 reps count, as before
        awaitTrue("logged AUTO weight saved") { savedPref(10)?.lastReps == 9 }
    }

    @Test
    fun `a set logged with the weight still on counts only its full reps toward the goal`() {
        startBench(targetReps = 20)
        lift(full = 5, lighter = 3, release = false)
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(5, loggedSets.single().int("repsCompleted"))
        assertEquals(3, loggedSets.single().int("assistedReps"))
        awaitTrue("AUTO weight saved") { savedPref(20)?.lastReps == 5 }
        assertEquals(18.0, savedPref(20)?.weightLb)
    }

    @Test
    fun `a typed count never brings back lighter reps taken away by hand`() {
        startBench(targetReps = 10)
        lift(full = 0, lighter = 2)
        assertEquals(true, repo.adjustSetReps(-1))
        assertEquals(true, repo.adjustSetReps(-1))
        assertEquals(AssistedRepTracker.Shown(0, 0, null, true), repo.lighterRepsFlow.value)
        repo.logCompletedSet(2)
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(2, loggedSets.single().int("repsCompleted"))
        assertNull(loggedSets.single().int("assistedReps"))
    }

    @Test
    fun `a lighter rep taken away by hand stays away when a rep is added back or lifted`() {
        startBench(targetReps = 10)
        lift(full = 0, lighter = 2, release = false)
        // No full rep to take: −1 takes a lighter one, for good
        assertEquals(true, repo.adjustSetReps(-1))
        assertEquals(AssistedRepTracker.Shown(0, 1, "burnout", true), repo.lighterRepsFlow.value)
        // A +1 by hand is a full rep
        assertEquals(true, repo.adjustSetReps(1))
        assertEquals(AssistedRepTracker.Shown(1, 1, "burnout", true), repo.lighterRepsFlow.value)
        // −1 takes the full rep; a full rep lifted next is full too
        assertEquals(true, repo.adjustSetReps(-1))
        repeat(4) { frame(on = true, reps = 2, base = 20.0) }
        frame(on = true, reps = 3, base = 20.0)
        assertEquals(AssistedRepTracker.Shown(1, 1, "burnout", true), repo.lighterRepsFlow.value)
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(1, loggedSets.single().int("repsCompleted"))
        assertEquals(1, loggedSets.single().int("assistedReps"))
        assertEquals(14.0, loggedSets.single().double("assistedVolumeLb"))
        awaitTrue("AUTO weight saved") { savedPref(10)?.lastReps == 1 }
    }

    /**
     * A mid-lift log that left the set counting (a phone log whose set wasn't used up, or a Work-In log the engine
     * didn't end): its reps and lighter reps are set as [SwonalRepository]'s log records them, since no flow a test can
     * drive here keeps the set counting after a log. A −1 that then takes a lighter rep drops the log's share too, so
     * the release still counts the lighter reps since the log as before: never more full reps.
     */
    @Test
    fun `a lighter rep taken away by hand after a mid-lift log keeps the release's count of lighter reps since the log`() {
        startBench(targetReps = 10)
        lift(full = 0, lighter = 2, release = false)
        val tracker = SwonalRepository::class.java.getDeclaredField("setRepTracker").apply { isAccessible = true }.get(repo)
        val generation = tracker.javaClass.getMethod("getGeneration").invoke(tracker) as Long
        fun field(name: String) = SwonalRepository::class.java.getDeclaredField(name).apply { isAccessible = true }
        synchronized(field("telemetryLock").get(repo)!!) {
            field("consumedReps").setInt(repo, 2)
            field("consumedLighterReps").setInt(repo, 2)
            field("consumedRepsGeneration").setLong(repo, generation)
        }
        // One more lighter rep, then −1 with no full rep left: it takes a lighter one
        repeat(4) { frame(on = true, reps = 2, base = 14.0) }
        frame(on = true, reps = 3, base = 20.0)
        assertEquals(true, repo.adjustSetReps(-1))
        assertEquals(AssistedRepTracker.Shown(0, 2, "burnout", true), repo.lighterRepsFlow.value)
        // Two full reps, then let go: 2 reps since the log, 1 of them lighter (as before the trim), so 1 full rep
        repeat(2) { i ->
            repeat(4) { frame(on = true, reps = 3 + i, base = 20.0) }
            frame(on = true, reps = 4 + i, base = 20.0)
        }
        frame(on = false)
        awaitTrue("release saved") { savedPref(10)?.lastReps != null }
        assertEquals(1, savedPref(10)?.lastReps)
        assertEquals(emptyList<JsonObject>(), loggedSets.toList())
    }

    @Test
    fun `a paused Free Lift set keeps its lighter reps and logs them all`() {
        lift(full = 3, lighter = 2)
        lift(full = 2, lighter = 1)
        assertEquals(8, repo.setRepCountFlow.value)
        assertEquals(AssistedRepTracker.Shown(5, 3, "burnout", true), repo.lighterRepsFlow.value)
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        assertEquals(5, loggedSets.single().int("repsCompleted"))
        assertEquals(3, loggedSets.single().int("assistedReps"))
    }

    @Test
    fun `COMPLETED REPS shows the lighter reps apart while they are held`() {
        startBench(targetReps = 20)
        lift(full = 5, lighter = 3, release = false)
        assertEquals(8, repo.setRepCountFlow.value)
        assertEquals(AssistedRepTracker.Shown(5, 3, "burnout", true), repo.lighterRepsFlow.value)
        // Held across the weight going off
        frame(on = false)
        assertEquals(AssistedRepTracker.Shown(5, 3, "burnout", true), repo.lighterRepsFlow.value)
        // −1 takes a full rep first
        assertEquals(true, repo.adjustSetReps(-1))
        assertEquals(AssistedRepTracker.Shown(4, 3, "burnout", true), repo.lighterRepsFlow.value)
        // Logged: the next set starts at 0, its slot kept while the mode has an assist
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedSets.isNotEmpty() }
        awaitTrue("count cleared") { repo.lighterRepsFlow.value == AssistedRepTracker.Shown(0, 0, null, true) }
        // A mode without an assist frees the slot
        frame(on = false, mode = "standard")
        assertEquals(AssistedRepTracker.Shown.NONE, repo.lighterRepsFlow.value)
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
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
        const val FRAME_MS = 33L
        /** Frames spanning one settle time and a bit. */
        const val SETTLE_FRAMES = 17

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
}
