package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections

/**
 * A step change that couldn't confirm the weight off skips the next step's attachment; turning the
 * weight back on then waits until the daemon reports that attachment. Turning it off never waits.
 */
class StepAttachmentInterlockTest {

    private class MemoryPrefs : SharedPreferences {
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
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private val seedJson = """
        {
          "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-squat", "name": "Front Squat", "muscleGroup": "Legs", "accessory": "BAR", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-pushdown", "name": "Rope Pushdown", "muscleGroup": "Arms", "accessory": "ROPE", "defaultWeight": 30, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-pushup", "name": "Push-Up", "muscleGroup": "Chest", "accessory": "BODYWEIGHT", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        val messages: MutableList<String>,
        private val daemonPaths: List<String>
    ) {
        /** How many emergency disengages reached the (fake) daemon's HTTP fallback so far. */
        fun disableRequests(): Int = synchronized(daemonPaths) { daemonPaths.count { it == "/api/motor/disable" } }
    }

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-attachment-interlock-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val paths = mutableListOf<String>()
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(paths) { paths += request.path.orEmpty() }
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        daemon.start()
        val repo = SwonalRepository(
            prefs = SwonalPreferences(context),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${daemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        val messages = Collections.synchronizedList(mutableListOf<String>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                Harness(repo, messages, paths).body()
            }
        } finally {
            scope.cancel()
            daemon.shutdown()
            tempDir.deleteRecursively()
        }
    }

    /** Starts Bench (handles) -> Front Squat (bar) -> Rope Pushdown (rope), one set each. */
    private suspend fun Harness.startRoutine() {
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val items = listOf("Bench Press", "Front Squat", "Rope Pushdown").map { name ->
            WorkoutBlockItem(exerciseId = ui.exercises.first { it.name == name }.id, sets = 1, targetReps = 10, targetWeightLb = 30.0)
        }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = alexId,
                name = "Mixed",
                blocks = items.map { WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = listOf(it)) }
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null ||
                repo.uiStateFlow.value.routineSteps.size != 3
            ) delay(20)
        }
    }

    private fun Harness.daemonReports(weightOn: Boolean, accessory: String) =
        repo.handleLocalTelemetryFrameForTest(TelemetryFrame(weightEnabled = weightOn, accessory = accessory))

    /** Steps with the weight still reported on, so the step's attachment is skipped. */
    private suspend fun Harness.stepUnderLoad(delta: Int, expectedRefusal: String) {
        daemonReports(weightOn = true, accessory = "HANDLES")
        repo.stepRoutine(delta)
        withTimeout(5_000) { while (repo.weightOnRefusal() != expectedRefusal) delay(20) }
    }

    /** Runs [action] and returns the kiosk messages it shows (they arrive on another thread). */
    private suspend fun Harness.messagesFrom(expected: Int, action: () -> Unit): List<String> {
        messages.clear()
        action()
        withTimeout(5_000) { while (messages.size < expected) delay(10) }
        delay(150) // room for a further (unexpected) message to show up
        return messages.toList()
    }

    @Test
    fun `weight on is refused after a failed disengage until telemetry reports the attachment`() = withRepo {
        startRoutine()
        stepUnderLoad(1, "Select the bar attachment before turning the weight on.")
        withTimeout(5_000) { while (messages.none { it.contains("select the bar attachment") }) delay(20) }

        // The lifter turns the weight off, but the daemon still has the handles.
        daemonReports(weightOn = false, accessory = "HANDLES")
        val refusal = "Select the bar attachment before turning the weight on."
        assertEquals(listOf(refusal), messagesFrom(1) { repo.toggleWeight() })
        repo.markUiHeartbeat(isForeground = true)
        assertEquals(listOf(refusal), messagesFrom(1) { repo.setWeightEnabled(true) })

        // Selecting the attachment pill still works with the weight off; once the daemon reports
        // the bar, turning the weight on goes ahead (here it can't reach a motor, and says so).
        repo.setAccessory("BAR")
        daemonReports(weightOn = false, accessory = "BAR")
        assertNull(repo.weightOnRefusal())
        assertEquals(listOf("Unable to reach local daemon or server"), messagesFrom(1) { repo.toggleWeight() })
    }

    @Test
    fun `a later step change supersedes the requirement`() = withRepo {
        startRoutine()
        stepUnderLoad(1, "Select the bar attachment before turning the weight on.")
        // Still under load: the next step's attachment is what's owed now.
        stepUnderLoad(1, "Select the rope attachment before turning the weight on.")

        // Weight off, then back to the squat step: its attachment is sent, so nothing is owed.
        daemonReports(weightOn = false, accessory = "HANDLES")
        repo.stepRoutine(-1)
        withTimeout(5_000) { while (repo.weightOnRefusal() != null) delay(20) }
    }

    @Test
    fun `a set logged under load requires the next step's attachment`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true, accessory = "HANDLES")
        assertEquals(
            listOf("Set logged, but the weight is still on. Turn it off, then select the bar attachment and check the next step's weight."),
            messagesFrom(1) { repo.logCompletedSet(10) }
        )
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        assertEquals("Select the bar attachment before turning the weight on.", repo.weightOnRefusal())

        // With the weight off, the next set's advance sends the rope step's attachment: nothing is owed.
        daemonReports(weightOn = false, accessory = "HANDLES")
        repo.logCompletedSet(10)
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.currentStepIdx != 2 || repo.weightOnRefusal() != null) delay(20)
        }
    }

    @Test
    fun `a lifter change or finishing the workout keeps the requirement`() = withRepo {
        startRoutine()
        stepUnderLoad(1, "Select the bar attachment before turning the weight on.")
        val refusal = "Select the bar attachment before turning the weight on."
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id

        // Neither sends the attachment, and the squat is still the exercise shown.
        repo.switchUser(alexId)
        delay(300)
        assertEquals(refusal, repo.weightOnRefusal())
        repo.finishWorkout()
        withTimeout(5_000) { while (repo.uiStateFlow.value.routineSteps.isNotEmpty()) delay(20) }
        delay(150)
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals(refusal, repo.weightOnRefusal())

        // Selecting the bar meets it.
        daemonReports(weightOn = false, accessory = "BAR")
        assertNull(repo.weightOnRefusal())
    }

    @Test
    fun `a skipped bodyweight attachment is not waited for`() = withRepo {
        startRoutine()
        stepUnderLoad(1, "Select the bar attachment before turning the weight on.")
        // The kiosk has no bodyweight pill: picking such an exercise under load replaces the bar
        // requirement with none, and the message doesn't ask for an attachment it can't select.
        val pushUp = repo.uiStateFlow.value.exercises.first { it.name == "Push-Up" }
        assertEquals(
            listOf("Weight is still on. Turn it off and check the weight."),
            messagesFrom(1) { repo.selectFreeExercise(pushUp) }
        )
        assertNull(repo.weightOnRefusal())
    }

    @Test
    fun `turning the weight off is never refused`() = withRepo {
        startRoutine()
        stepUnderLoad(1, "Select the bar attachment before turning the weight on.")
        daemonReports(weightOn = true, accessory = "HANDLES")

        val before = disableRequests()
        messages.clear()
        repo.toggleWeight()
        repo.setWeightEnabled(false)
        repo.disableWeight()
        withTimeout(5_000) { while (disableRequests() < before + 3) delay(20) }
        delay(150)
        assertFalse(messages.any { it.startsWith("Select the") }, "turning it off must not be refused: $messages")
    }
}
