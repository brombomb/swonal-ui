package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * "Keep Weight Changes" as SwonalRepository runs it: a weight set with +/- or the keypad on a routine step loads on
 * the routine's other steps of the exercise planned the same way ([WeightCarry]). Same harness as
 * [AutoAdjustFirstSetOnlyRepositoryTest].
 */
class KeepWeightChangesRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        val tempDir = Files.createTempDirectory("swonal-keep-weight-test-").toFile()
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

    private fun telemetry() = repo.latestTelemetryFrame()

    private fun step() = repo.uiStateFlow.value.currentStepIdx

    private fun autoAdjust(on: Boolean, userId: String = "u-alex") {
        repo.setAutoAdjustWeights(on)
        awaitTrue("Auto-Adjust saved") { runBlocking { repo.localEngine.getAutoAdjustWeights(userId) } == on }
    }

    private fun startRoutine(items: List<WorkoutBlockItem>) {
        val before = repo.uiStateFlow.value.sessionState.activeSessionId
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "t-keep-weight", userId = "u-alex", name = "Keep Weight", blocks = items.map { WorkoutBlock(items = listOf(it)) })
        )
        awaitTrue("routine started") {
            val ui = repo.uiStateFlow.value
            ui.routineSteps.isNotEmpty() && ui.currentStepIdx == 0 &&
                ui.sessionState.activeSessionId != null && ui.sessionState.activeSessionId != before
        }
    }

    /** One lift of [reps] at [lb], released. */
    private fun lift(reps: Int, lb: Double) {
        frame(on = false, lb = lb)
        frame(on = true, lb = lb)
        frame(on = true, reps = reps, lb = lb)
        frame(on = false, lb = lb)
    }

    /**
     * [lift], then the set is logged as a lifter's would be. With the Auto-Complete timer off, a release at
     * the rep goal of the routine step shown or above auto-logs the set, so there is no tap then: one would
     * race that log, and once the log has counted the set, the tap is for the next step (see
     * [SwonalRepository.logCompletedSet]) and would log these reps there too. Below the goal, with the timer
     * on, or with no routine step (Free Lift), nothing logs the set on its release: "Complete & Log Set" is
     * tapped. [reps] is the set's whole count (one lift per set).
     */
    private fun liftAndTap(reps: Int, lb: Double) {
        val ui = repo.uiStateFlow.value
        val autoLogs = ui.autoCompleteTimerSec == 0 && ui.currentStep?.let { reps >= it.targetReps } == true
        lift(reps, lb)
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

    private fun keepChanges(on: Boolean) {
        assertTrue(repo.setKeepWeightChanges(on, "u-alex"))
        assertEquals(on, repo.isKeepWeightChanges("u-alex"))
    }

    private fun bench(sets: Int, lb: Double = 50.0, auto: Boolean = false) =
        WorkoutBlockItem(BENCH, sets = sets, targetReps = 10, targetWeightLb = lb, autoWeight = auto)

    /** Starts [items] with the weight off and waits for the first step's planned [lb]. */
    private fun start(vararg items: WorkoutBlockItem, lb: Double = 50.0) {
        frame(on = false, lb = 99.0)
        startRoutine(items.toList())
        awaitTrue("first step's weight") { telemetry().targetWeightLb == lb }
    }

    /** Moves [delta] steps with Next or Prev, the dial marked first so the weight seen is the one that step loads. */
    private fun move(delta: Int) {
        val to = step() + delta
        frame(on = false, lb = 99.0)
        repo.stepRoutine(delta)
        awaitTrue("step $to") { step() == to }
    }

    @Test
    fun `off by default, and off, the next set loads its planned weight`() {
        assertFalse(repo.isKeepWeightChanges("u-alex"))
        start(bench(sets = 2))
        repo.stepWeight(10.0)
        assertEquals(60.0, telemetry().targetWeightLb)
        liftAndLog(reps = 10, lb = 60.0, nextIdx = 1)
        awaitTrue("planned weight") { telemetry().targetWeightLb == 50.0 }
    }

    @Test
    fun `a weight raised on set 1 loads on the later sets, lighter back-off sets keep theirs`() {
        keepChanges(true)
        start(bench(sets = 3), bench(sets = 1, lb = 40.0))
        repo.stepWeight(5.0)
        repo.stepWeight(5.0)
        liftAndLog(reps = 10, lb = 60.0, nextIdx = 1)
        awaitTrue("set 2 at 60") { telemetry().targetWeightLb == 60.0 }
        liftAndLog(reps = 10, lb = 60.0, nextIdx = 2)
        awaitTrue("set 3 at 60") { telemetry().targetWeightLb == 60.0 }
        liftAndLog(reps = 10, lb = 60.0, nextIdx = 3)
        awaitTrue("back-off set at 40") { telemetry().targetWeightLb == 40.0 }
        // The plan itself is untouched
        assertEquals(listOf(50.0, 50.0, 50.0, 40.0), repo.uiStateFlow.value.routineSteps.map { it.targetWeightLb })
    }

    @Test
    fun `on a per-side step, a change on either side is kept for both sides of the later sets`() {
        keepChanges(true)
        start(bench(sets = 3).copy(perSide = true))
        assertEquals(listOf(1, 2, 1, 2, 1, 2), repo.uiStateFlow.value.routineSteps.map { it.side })
        repo.stepWeight(10.0)
        // Side 2 keeps what the motor has: nothing is sent, so the dial still shows Side 1's weight.
        liftAndLog(reps = 10, lb = 60.0, nextIdx = 1, markLb = 60.0)
        assertEquals(60.0, telemetry().targetWeightLb)
        repo.stepWeight(5.0)
        liftAndLog(reps = 10, lb = 65.0, nextIdx = 2)
        awaitTrue("set 2, side 1 at 65") { telemetry().targetWeightLb == 65.0 }
        liftAndLog(reps = 10, lb = 65.0, nextIdx = 3, markLb = 65.0)
        assertEquals(65.0, telemetry().targetWeightLb)
        liftAndLog(reps = 10, lb = 65.0, nextIdx = 4)
        awaitTrue("set 3, side 1 at 65") { telemetry().targetWeightLb == 65.0 }
        // Back to the set before by hand: its Side 2 isn't a switch from Side 1 then, so it loads the kept weight.
        move(-1)
        awaitTrue("set 2, side 2 at 65") { telemetry().targetWeightLb == 65.0 }
    }

    @Test
    fun `off, a per-side step's Side 2 keeps Side 1's weight and the next set loads the planned one`() {
        start(bench(sets = 2).copy(perSide = true))
        repo.stepWeight(10.0)
        liftAndLog(reps = 10, lb = 60.0, nextIdx = 1, markLb = 60.0)
        assertEquals(60.0, telemetry().targetWeightLb)
        liftAndLog(reps = 10, lb = 60.0, nextIdx = 2)
        awaitTrue("set 2, side 1 at the planned weight") { telemetry().targetWeightLb == 50.0 }
    }

    @Test
    fun `a weight lowered under load, and one typed on the keypad, are kept too`() {
        keepChanges(true)
        start(bench(sets = 3))
        frame(on = true, lb = 50.0)
        repo.stepWeight(-5.0)
        assertEquals(45.0, telemetry().targetWeightLb)
        liftAndLog(reps = 10, lb = 45.0, nextIdx = 1)
        awaitTrue("set 2 at 45") { telemetry().targetWeightLb == 45.0 }
        assertTrue(repo.enterWeight(35.0))
        liftAndLog(reps = 10, lb = 35.0, nextIdx = 2)
        awaitTrue("set 3 at 35") { telemetry().targetWeightLb == 35.0 }
    }

    @Test
    fun `the other side, its own item, loads it, with an exercise in between keeping its own`() {
        keepChanges(true)
        start(bench(sets = 1), WorkoutBlockItem("ex-row", sets = 1, targetReps = 10, targetWeightLb = 50.0), bench(sets = 1))
        repo.stepWeight(10.0)
        move(1)
        assertEquals(50.0, telemetry().targetWeightLb)
        move(1)
        assertEquals(60.0, telemetry().targetWeightLb)
        move(-2)
        assertEquals(60.0, telemetry().targetWeightLb)
    }

    @Test
    fun `a routine started again starts at its planned weights`() {
        keepChanges(true)
        start(bench(sets = 2))
        repo.stepWeight(10.0)
        start(bench(sets = 2))
        move(1)
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `turned off mid-workout, the next set loads its planned weight again`() {
        keepChanges(true)
        start(bench(sets = 2))
        repo.stepWeight(10.0)
        keepChanges(false)
        move(1)
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `an Auto step follows Auto-Adjust while it is on, and keeps the change while it is off`() {
        keepChanges(true)
        autoAdjust(true)
        // No history: an AUTO step starts at 20 lb
        start(bench(sets = 2, auto = true), lb = 20.0)
        repo.stepWeight(10.0)
        move(1)
        assertEquals(20.0, telemetry().targetWeightLb)
        autoAdjust(false)
        start(bench(sets = 2, auto = true), lb = 50.0)
        repo.stepWeight(10.0)
        move(1)
        assertEquals(60.0, telemetry().targetWeightLb)
    }

    @Test
    fun `a change put back because the motor can't be reached isn't kept`() {
        keepChanges(true)
        start(bench(sets = 2))
        // A motor was seen moments ago, and no link takes the tap: the dial goes back
        repo.motorLinkGraceMs = 600_000L
        repo.noteMotorLinkSeenForTest()
        repo.stepWeight(10.0)
        assertEquals(50.0, telemetry().targetWeightLb)
        // No motor expected any more: the dial shows what a step loads
        repo.motorLinkGraceMs = -1L
        move(1)
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `a weight cut to the range as it was sent is kept as sent, not as tapped`() {
        keepChanges(true)
        start(bench(sets = 2))
        val limits = repo.uiStateFlow.value.weightLimits
        // The range shrinks between the tap's step (60 lb) and its send
        repo.beforeSetWeightForTest = {
            repo.beforeSetWeightForTest = null
            repo.setWeightLimitsForTest(limits.copy(maxLb = 55.0))
        }
        repo.stepWeight(10.0)
        assertEquals(55.0, telemetry().targetWeightLb)
        repo.setWeightLimitsForTest(limits)
        move(1)
        assertEquals(55.0, telemetry().targetWeightLb)
    }

    @Test
    fun `the setting is saved only for the active lifter, and never while locked`() {
        assertFalse(repo.isKeepWeightChanges(null))
        assertFalse(repo.setKeepWeightChanges(true, "u-sam"))
        assertFalse(repo.setKeepWeightChanges(true, null))
        keepChanges(true)
        assertFalse(repo.isKeepWeightChanges("u-sam"))
        setLocked(true)
        assertFalse(repo.setKeepWeightChanges(false, "u-alex"))
        assertTrue(repo.isKeepWeightChanges("u-alex"))
    }

    /** Locks the kiosk (passcode required), as the startup lock check does. */
    private fun setLocked(locked: Boolean) {
        val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(repo) as MutableStateFlow<KioskUiState>).update { it.copy(authRequired = locked) }
    }

    /**
     * Waits up to 15 s for [condition]. A timeout's error starts at the caller's line, not this one's: the CI log shows a failure as its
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
}
