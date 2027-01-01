package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SetTiming
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files

/**
 * A set a Companion logs through the kiosk's embedded API on an AUTO routine step (Auto-Adjust Weights) while it
 * runs the routine (the kiosk shows the set, but no routine of its own): the body names the AUTO step it was lifted
 * on (`autoStep`), and the kiosk remembers the lift there, as after its own AUTO sets, so the lifter's next AUTO set
 * at that rep goal loads the adjusted weight. Only for a lifter with Auto-Adjust ON, and never from a malformed step.
 */
class CompanionAutoRememberTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        tempDir = Files.createTempDirectory("swonal-companion-auto-test-").toFile()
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
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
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

    private fun frame(on: Boolean, reps: Int = 0, lb: Double = 50.0) =
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = "standard", modifierPct = 0)
        )

    private fun savedPref(userId: String, exerciseId: String, scope: String): ExercisePref? =
        runBlocking { repo.localEngine.getExercisePref(userId, exerciseId, scope) }

    private fun autoAdjust(on: Boolean) {
        repo.setAutoAdjustWeights(on)
        awaitTrue("Auto-Adjust saved") { runBlocking { repo.localEngine.getAutoAdjustWeights("u-alex") } == on }
    }

    private fun firstSetOnly(on: Boolean) {
        assertEquals(true, repo.setAutoAdjustFirstSetOnly(on, "u-alex"))
        assertEquals(on, repo.isAutoAdjustFirstSetOnly("u-alex"))
    }

    /**
     * A session for Alex, the kiosk showing the seated row in Free Lift (what it shows while a Companion runs a
     * routine on it), and one lift of [reps] at 50 lb in standard, released: the session's id.
     */
    private fun companionRowLifted(reps: Int): String {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false)
        frame(on = true)
        frame(on = true, reps = reps)
        frame(on = false)
        return sessionId
    }

    /**
     * Alex's phone logs set [setNumber] of the row at 50 lb, [reps] reps, step 0 of a routine planned at [planReps]
     * reps, with [autoStep] (and [assisted], more body fields such as lighter reps): the status.
     */
    private fun postSet(
        sessionId: String, reps: Int, autoStep: String?, planReps: Int = 10, setNumber: Int = 1, assisted: String = ""
    ): Int {
        val mediaDir = Files.createTempDirectory("swonal-companion-auto-media-").toFile()
        val server = EmbeddedSwonalServer(
            repo = repo, port = 0, mediaDir = mediaDir, webAssetOpener = { null }, mediaAssetOpener = { null }
        )
        server.startServer()
        try {
            val auto = autoStep?.let { ""","autoStep":$it""" } ?: ""
            val body = """{"userId":"u-alex","exerciseId":"$ROW","setNumber":$setNumber,"mode":"standard","modifierPct":0,""" +
                """"weightLb":50,"repsCompleted":$reps$assisted,"targetReps":$planReps,"targetWeightLb":null,"blockIndex":0,"stepIndex":0$auto}"""
            val conn = java.net.URL("http://127.0.0.1:${server.listeningPort}/api/sessions/$sessionId/sets").openConnection()
                as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray()) }
                return conn.responseCode
            } finally {
                conn.disconnect()
            }
        } finally {
            server.stopServer()
            mediaDir.deleteRecursively()
        }
    }

    @Test
    fun `a Companion's AUTO set is remembered at its rep goal, adjusted as after the kiosk's own AUTO set`() {
        autoAdjust(true)
        val sessionId = companionRowLifted(reps = 8)
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = """{"targetReps":10,"mode":"standard","modifierPct":0}"""))
        // 2 short of 10 at 50 lb: -10%, remembered at this rep goal, as after the kiosk's own AUTO set
        awaitTrue("AUTO weight saved") { savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.weightLb == 45.0 }
        assertEquals(8, savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.lastReps)
    }

    @Test
    fun `goal 8, a Companion's own split of 8 full reps with 5 lighter ones apart keeps the AUTO weight`() {
        autoAdjust(true)
        // A regression guard, not proof of the kiosk's split: a phone's log passes no full reps of the kiosk's own
        // (adjustReps null), so this holds on main too. The kiosk counted all 13 (no motor fields here); the Companion
        // logs 8 full with 5 lighter apart, and only the 8 it sends as reps count toward the goal: met, not beaten by 2
        val sessionId = companionRowLifted(reps = 13)
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = """{"targetReps":8,"mode":"standard","modifierPct":0}""", planReps = 8,
            assisted = ""","assistedReps":5,"assistedVolumeLb":175"""))
        awaitTrue("AUTO weight saved") { savedPref("u-alex", ROW, ExercisePref.routineScope(8))?.lastReps == 8 }
        assertEquals(50.0, savedPref("u-alex", ROW, ExercisePref.routineScope(8))?.weightLb)
    }

    @Test
    fun `goal 8, a Companion's own split of 10 full reps with 5 lighter ones apart adds 10 percent`() {
        autoAdjust(true)
        // A regression guard (the phone's own split, as above): holds on main too
        val sessionId = companionRowLifted(reps = 15)
        assertEquals(201, postSet(sessionId, reps = 10, autoStep = """{"targetReps":8,"mode":"standard","modifierPct":0}""", planReps = 8,
            assisted = ""","assistedReps":5,"assistedVolumeLb":175"""))
        awaitTrue("AUTO weight saved") { savedPref("u-alex", ROW, ExercisePref.routineScope(8))?.lastReps == 10 }
        assertEquals(55.0, savedPref("u-alex", ROW, ExercisePref.routineScope(8))?.weightLb)
    }

    @Test
    fun `goal 8, a Companion's paused set that passes the goal keeps the AUTO weight`() {
        autoAdjust(true)
        // 6 reps, a pause, 7 more: 13 on goal 8 would add 10 percent in one go; only the 7 after the pause could beat it
        val sessionId = companionRowLifted(reps = 7)
        assertEquals(201, postSet(sessionId, reps = 13, planReps = 8,
            autoStep = """{"targetReps":8,"mode":"standard","modifierPct":0,"pausedReps":6}"""))
        awaitTrue("AUTO weight saved") { savedPref("u-alex", ROW, ExercisePref.routineScope(8))?.lastReps == 8 }
        assertEquals(50.0, savedPref("u-alex", ROW, ExercisePref.routineScope(8))?.weightLb)
    }

    @Test
    fun `a Companion's set whose weight changed partway is saved as lifted, and never raises the weight it ended at`() {
        autoAdjust(true)
        val sessionId = companionRowLifted(reps = 8)
        val parts = ""","weightParts":[{"weightLb":45,"reps":4},{"weightLb":50,"reps":8}]"""
        assertEquals(201, postSet(sessionId, reps = 12, autoStep = """{"targetReps":10,"mode":"standard","modifierPct":0}""", assisted = parts))
        val set = runBlocking { repo.localEngine.listSessions("u-alex") }.flatMap { it.setLogs }.single()
        assertEquals(listOf(45.0, 580.0), listOf(set.weightLb, set.volumeLb))
        assertEquals(listOf(SetTiming.Part(45.0, 4), SetTiming.Part(50.0, 8)), set.timing?.parts)
        settleSaves()
        // Its 12 meet the goal of 10, but only 8 of them were at 50 lb: 50 stays
        assertEquals(50.0, savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a Companion's set corrected back to the reps before its weight changed is saved at their weight`() {
        val sessionId = companionRowLifted(reps = 5)
        val parts = ""","weightParts":[{"weightLb":45,"reps":4},{"weightLb":50,"reps":1}]"""
        assertEquals(201, postSet(sessionId, reps = 4, autoStep = null, assisted = parts))
        val set = runBlocking { repo.localEngine.listSessions("u-alex") }.flatMap { it.setLogs }.single()
        assertEquals(listOf(45.0, 180.0), listOf(set.weightLb, set.volumeLb))
        assertNull(set.timing?.parts)
    }

    @Test
    fun `a Companion's malformed weight parts are ignored, and the set still logged as sent`() {
        val sessionId = companionRowLifted(reps = 8)
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = null, assisted = ""","weightParts":[{"weightLb":"45","reps":4},{"weightLb":50,"reps":4}]"""))
        val set = runBlocking { repo.localEngine.listSessions("u-alex") }.flatMap { it.setLogs }.single()
        assertEquals(listOf(50.0, 400.0), listOf(set.weightLb, set.volumeLb))
        assertNull(set.timing?.parts)
    }

    @Test
    fun `a Companion's second log of the same lift doesn't adjust its AUTO weight again`() {
        autoAdjust(true)
        val sessionId = companionRowLifted(reps = 8)
        val auto = """{"targetReps":10,"mode":"standard","modifierPct":0}"""
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = auto))
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = auto, setNumber = 2))
        settleSaves()
        // Adjusted once (50 -> 45), not again from that (-> 40.5): no newer lift was seen on the kiosk
        assertEquals(45.0, savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `with First Set Only, a Companion's first AUTO set adjusts and a later one doesn't`() {
        autoAdjust(true)
        firstSetOnly(true)
        val sessionId = companionRowLifted(reps = 8)
        val auto = """{"targetReps":10,"mode":"standard","modifierPct":0}"""
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = auto))
        awaitTrue("AUTO weight saved") { savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.weightLb == 45.0 }
        // Set 2 lifted on the kiosk, 12 of 10: not the exercise's first logged set, so no adjustment from it
        frame(on = true)
        frame(on = true, reps = 12)
        frame(on = false)
        assertEquals(201, postSet(sessionId, reps = 12, autoStep = auto, setNumber = 2))
        settleSaves()
        // Set 2's lift was seen: it is their Free Lift weight on the row now
        assertEquals(12, savedPref("u-alex", ROW, ExercisePref.SCOPE_FREE_LIFT)?.lastReps)
        assertEquals(45.0, savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.weightLb)
        assertEquals(8, savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.lastReps)
    }

    @Test
    fun `with First Set Only, a Companion's first AUTO set logged with no lift on the kiosk uses up the adjustment`() {
        autoAdjust(true)
        firstSetOnly(true)
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false)
        val auto = """{"targetReps":10,"mode":"standard","modifierPct":0}"""
        // Set 1: reps entered on the phone, nothing lifted on the kiosk
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = auto))
        // Set 2 lifted on the kiosk, 12 of 10: not the exercise's first logged set, so its AUTO weight stays unset
        frame(on = true)
        frame(on = true, reps = 12)
        frame(on = false)
        assertEquals(201, postSet(sessionId, reps = 12, autoStep = auto, setNumber = 2))
        settleSaves()
        // Set 2's lift was seen: it is their Free Lift weight on the row now
        assertEquals(12, savedPref("u-alex", ROW, ExercisePref.SCOPE_FREE_LIFT)?.lastReps)
        assertNull(savedPref("u-alex", ROW, ExercisePref.routineScope(10)))
    }

    @Test
    fun `a Companion's one-side AUTO set adjusts once, after Side 2, by the weaker side`() {
        for (first in listOf(false, true)) {
            autoAdjust(true)
            firstSetOnly(first)
            val sessionId = companionRowLifted(reps = 8)
            val auto = """{"targetReps":10,"mode":"standard","modifierPct":0}"""
            fun row() = savedPref("u-alex", ROW, ExercisePref.routineScope(10))
            assertEquals(201, postSet(sessionId, reps = 8, autoStep = auto, assisted = ""","side":1"""))
            settleSaves()
            assertEquals(50.0, row()?.weightLb, "Side 1 alone adjusts nothing (First Set Only $first)")
            frame(on = true)
            frame(on = true, reps = 12)
            frame(on = false)
            assertEquals(201, postSet(sessionId, reps = 12, autoStep = auto, assisted = ""","side":2"""))
            settleSaves()
            // Side 1 was 2 short: down 10 %, though Side 2 beat the goal by 2
            assertEquals(45.0, row()?.weightLb, "First Set Only $first")
        }
    }

    @Test
    fun `a Companion's pause on one side never raises the AUTO weight of a one-side set`() {
        autoAdjust(true)
        val plain = """{"targetReps":10,"mode":"standard","modifierPct":0}"""
        val paused = """{"targetReps":10,"mode":"standard","modifierPct":0,"pausedReps":8}"""
        for ((side1, side2) in listOf(paused to plain, plain to paused)) {
            val sessionId = companionRowLifted(reps = 12)
            assertEquals(201, postSet(sessionId, reps = 12, autoStep = side1, assisted = ""","side":1"""))
            frame(on = true)
            frame(on = true, reps = 12)
            frame(on = false)
            assertEquals(201, postSet(sessionId, reps = 12, autoStep = side2, assisted = ""","side":2"""))
            settleSaves()
            assertEquals(50.0, savedPref("u-alex", ROW, ExercisePref.routineScope(10))?.weightLb)
        }
    }

    @Test
    fun `a Companion's AUTO step at another rep goal than the set's plan is ignored`() {
        autoAdjust(true)
        val sessionId = companionRowLifted(reps = 8)
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = """{"targetReps":10,"mode":"standard","modifierPct":0}""", planReps = 8))
        settleSaves()
        assertNull(savedPref("u-alex", ROW, ExercisePref.routineScope(10)))
        assertNull(savedPref("u-alex", ROW, ExercisePref.routineScope(8)))
    }

    @Test
    fun `a Companion's AUTO set for a lifter with Auto-Adjust OFF remembers no AUTO weight`() {
        autoAdjust(false)
        val sessionId = companionRowLifted(reps = 8)
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = """{"targetReps":10,"mode":"standard","modifierPct":0}"""))
        // The set is logged (201) and its own memory saved, but no AUTO row: OFF loads the step's weight
        settleSaves()
        assertNull(savedPref("u-alex", ROW, ExercisePref.routineScope(10)))
    }

    @Test
    fun `a Companion's set on a fixed step remembers no AUTO weight`() {
        autoAdjust(true)
        val sessionId = companionRowLifted(reps = 8)
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = null))
        settleSaves()
        assertNull(savedPref("u-alex", ROW, ExercisePref.routineScope(10)))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"targetReps":0,"mode":"standard","modifierPct":0}""",
            """{"targetReps":"10","mode":"standard","modifierPct":0}""",
            """{"targetReps":10,"mode":"bogus","modifierPct":0}""",
            """{"targetReps":10,"mode":"perturbation","modifierPct":20}""",
            """{"targetReps":10,"mode":"standard","modifierPct":101}""",
            """{"targetReps":10,"mode":"standard","modifierPct":"0"}""",
            """{"mode":"standard","modifierPct":0}""",
            "true"
        ]
    )
    fun `a Companion's malformed AUTO step is ignored, and the set still logged`(autoStep: String) {
        assertEquals(false, repo.prefs.experimentalModesEnabled)
        autoAdjust(true)
        val sessionId = companionRowLifted(reps = 8)
        assertEquals(201, postSet(sessionId, reps = 8, autoStep = autoStep))
        settleSaves()
        assertNull(savedPref("u-alex", ROW, ExercisePref.routineScope(10)))
    }

    /** Every remembered-settings save the log queued has run (an AUTO row is queued with the logged lift's own). */
    private fun settleSaves() = runBlocking { repo.awaitRememberedSavesForTest() }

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
        const val ROW = "ex-row"

        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }
}
