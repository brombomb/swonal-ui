package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.CoachSuggestedAction
import com.swonal.kiosk.model.LOAD_REFUSED_ENGAGED
import com.swonal.kiosk.model.LOAD_REFUSED_LINK_LOST
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
import com.swonal.kiosk.model.SwonalJson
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Whether the kiosk sent this command with require_disengaged. */
private fun JsonObject.requiresDisengaged(): Boolean = this[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull == true

/**
 * The step or exercise shown never changes until the weight is confirmed off: a logged set's
 * advance, Next/Prev, an exercise pick and a workout start turn the weight off first, and when it
 * still reads on they change nothing on screen and send nothing to the motor.
 */
class StepChangeWeightOffTest {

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
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-bea", "name": "Bea", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-squat", "name": "Front Squat", "muscleGroup": "Legs", "accessory": "BAR", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-pushdown", "name": "Rope Pushdown", "muscleGroup": "Arms", "accessory": "ROPE", "defaultWeight": 30, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        val messages: MutableList<String>,
        /** Every command the (fake) daemon received over its WebSocket, in order. */
        private val wsCommands: MutableList<JsonObject>,
        private val daemonPaths: List<String>,
        /** While set, the daemon reports the weight off as soon as it is asked to disengage. */
        val confirmOff: AtomicBoolean,
        /** The daemon's side of the kiosk's latest WebSocket, to push messages to the kiosk. */
        private val daemonSocket: AtomicReference<WebSocket?>,
        /** While set, the daemon answers expect_accessory with an error (e.g. an attachment it doesn't know). */
        val rejectExpectAccessory: AtomicBoolean,
        /** What the daemon answers on /health (e.g. its configured weight range). */
        val healthJson: AtomicReference<String>,
        /**
         * While set (ENGAGED or LINK_LOST), the daemon refuses every set_accessory and set_weight
         * sent with require_disengaged, as tonal-daemon does with the weight on or its board link
         * down: an error reply naming the command, and nothing else (no reply on success).
         */
        val refuseLoads: AtomicReference<String?>
    ) {
        fun commands(type: String): List<JsonObject> = synchronized(wsCommands) {
            wsCommands.filter { it["type"]?.jsonPrimitive?.content == type }
        }

        fun commandTypes(): List<String> = synchronized(wsCommands) {
            wsCommands.mapNotNull { it["type"]?.jsonPrimitive?.content }.filter { it != "ping" }
        }

        fun clearCommands() = synchronized(wsCommands) { wsCommands.clear() }

        /** The attachment and weight commands the daemon received: what must not go out under load. */
        fun motorChanges(): List<JsonObject> = commands("set_accessory") + commands("set_weight")

        /**
         * The motor commands, in order: "set_accessory:X", "set_weight:LB", "enable_weight", each
         * with "!" appended when sent with require_disengaged.
         */
        fun motorLog(): List<String> = synchronized(wsCommands) {
            wsCommands.mapNotNull {
                val flag = if (it.requiresDisengaged()) "!" else ""
                when (it["type"]?.jsonPrimitive?.content) {
                    "set_accessory" -> "set_accessory:${it["accessory"]!!.jsonPrimitive.content}$flag"
                    "set_weight" -> "set_weight:${it["weight_lb"]!!.jsonPrimitive.double}$flag"
                    "enable_weight" -> "enable_weight$flag"
                    else -> null
                }
            }
        }

        fun accessoriesSent(): List<String> = commands("set_accessory").map { it["accessory"]!!.jsonPrimitive.content }

        /** The attachments declared with expect_accessory, in order (null: cleared). */
        fun declarations(): List<String?> = commands("expect_accessory").map {
            val acc = it["accessory"]
            if (acc == null || acc is JsonNull) null else acc.jsonPrimitive.content
        }

        /** The attachment commands, in order: "expect:X" for expect_accessory, "set:X" for set_accessory. */
        fun attachmentCommands(): List<String> = synchronized(wsCommands) {
            wsCommands.mapNotNull {
                val acc = it["accessory"]?.let { a -> if (a is JsonNull) null else a.jsonPrimitive.content }
                when (it["type"]?.jsonPrimitive?.content) {
                    "expect_accessory" -> "expect:$acc"
                    "set_accessory" -> "set:$acc"
                    else -> null
                }
            }
        }

        /** The daemon pushes [json] to the kiosk over its WebSocket. */
        fun daemonSends(json: String) {
            assertTrue(daemonSocket.get()?.send(json) == true, "no daemon socket to send on")
        }

        /** How many emergency disengages reached the daemon's HTTP fallback so far. */
        fun disableRequests(): Int = synchronized(daemonPaths) { daemonPaths.count { it == "/api/motor/disable" } }
    }

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-step-weight-off-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val paths = mutableListOf<String>()
        val wsCommands = mutableListOf<JsonObject>()
        val confirmOff = AtomicBoolean(false)
        val rejectExpect = AtomicBoolean(false)
        val healthJson = AtomicReference("{}")
        val refuseLoads = AtomicReference<String?>(null)
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val repoRef = AtomicReference<SwonalRepository?>(null)
        val openSockets = AtomicInteger(0)
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openSockets.incrementAndGet()
                daemonSocket.set(webSocket)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                openSockets.decrementAndGet()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                openSockets.decrementAndGet()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                synchronized(wsCommands) { wsCommands += obj }
                // Answer the kiosk's keepalive so it doesn't drop the socket as stalled.
                if (obj["type"]?.jsonPrimitive?.content == "ping") webSocket.send("""{"type":"pong"}""")
                if (obj["type"]?.jsonPrimitive?.content == "expect_accessory" && rejectExpect.get()) {
                    webSocket.send("""{"type":"error","command":"expect_accessory","message":"Unsupported accessory"}""")
                }
                val type = obj["type"]?.jsonPrimitive?.content
                val refusal = refuseLoads.get()
                if (refusal != null && obj.requiresDisengaged() && (type == "set_accessory" || type == "set_weight")) {
                    webSocket.send("""{"type":"error","code":"$refusal","command":"$type","message":"Refused: weight is engaged"}""")
                }
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                synchronized(paths) { paths += path }
                if (path == "/health") return MockResponse().setResponseCode(200).setBody(healthJson.get())
                if (path == "/api/motor/disable" && confirmOff.get()) {
                    repoRef.get()?.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false))
                }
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
        repoRef.set(repo)
        val messages = Collections.synchronizedList(mutableListOf<String>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                // Motor commands go to the daemon over its WebSocket.
                repo.localDaemon.start()
                withTimeout(5_000) { while (!repo.localDaemon.connected.value) delay(20) }
                Harness(repo, messages, wsCommands, paths, confirmOff, daemonSocket, rejectExpect, healthJson, refuseLoads).body()
            }
        } finally {
            // Close the daemon socket first, or the mock server can't shut down.
            repo.localDaemon.stop()
            runBlocking { withTimeout(5_000) { while (openSockets.get() > 0) delay(20) } }
            scope.cancel()
            daemon.shutdown()
            tempDir.deleteRecursively()
        }
    }

    /**
     * Starts Bench (handles) -> Front Squat (bar) -> Rope Pushdown (rope), one set each, weight off.
     * [viaMotor]: wait for the daemon to receive the first step's attachment and weight (false when
     * no daemon link is up). [exercises]: the steps' exercises instead (the first must be Bench).
     */
    private suspend fun Harness.startRoutine(
        viaMotor: Boolean = true,
        exercises: List<String> = listOf("Bench Press", "Front Squat", "Rope Pushdown")
    ) {
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val items = exercises.map { name ->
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
                repo.uiStateFlow.value.routineSteps.size != exercises.size ||
                (viaMotor && (accessoriesSent() != listOf("HANDLES") || commands("set_weight").isEmpty()))
            ) delay(20)
        }
        clearCommands()
    }

    private fun Harness.daemonReports(weightOn: Boolean, accessory: String = "HANDLES", linkLost: Boolean = false) =
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = weightOn, accessory = accessory, linkLost = linkLost))

    private suspend fun Harness.setsLogged(): Int {
        val ui = repo.uiStateFlow.value
        val sessionId = ui.sessionState.activeSessionId
        return repo.localEngine.listSessions(ui.users.first { it.name == "Alex" }.id)
            .firstOrNull { it.id == sessionId }?.setLogs?.size ?: 0
    }

    /** Runs [action] and returns the kiosk messages it shows (they arrive on another thread). */
    private suspend fun Harness.messagesFrom(expected: Int, action: () -> Unit): List<String> {
        messages.clear()
        action()
        withTimeout(5_000) { while (messages.size < expected) delay(10) }
        delay(150) // room for a further (unexpected) message or motor command to show up
        return messages.toList()
    }

    /**
     * The weight a refusal leaves owed. A step change's attachment and weight are refused in two
     * replies: the message comes with the first, the weight is owed once the second is handled.
     */
    private suspend fun Harness.awaitOwedWeight(lb: Double) {
        withTimeoutOrNull(5_000) { while (repo.owedWeightForTest() != lb) delay(10) }
        assertEquals(lb, repo.owedWeightForTest())
    }

    private fun Harness.userId(name: String): String = repo.uiStateFlow.value.users.first { it.name == name }.id

    private suspend fun Harness.switchTo(name: String) {
        val id = userId(name)
        repo.switchUser(id)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != id) delay(20) }
    }

    /** A one-step Rope Pushdown (rope) workout. */
    private fun Harness.armsBlocks(): List<WorkoutBlock> {
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        return listOf(
            WorkoutBlock(
                blockType = "STRAIGHT_SET",
                restSeconds = 60,
                items = listOf(WorkoutBlockItem(exerciseId = pushdown.id, sets = 1, targetReps = 10, targetWeightLb = 30.0))
            )
        )
    }

    private fun Harness.assertOnStep(idx: Int, exerciseName: String) {
        val ui = repo.uiStateFlow.value
        assertEquals(idx, ui.currentStepIdx)
        assertEquals(exerciseName, ui.activeExercise?.name)
    }

    @Test
    fun `a set logged under load stays on its step until the weight is off`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        assertTrue(disableRequests() > 0, "the weight must be turned off first")
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // This step's set is logged: another tap logs nothing and says what to do instead.
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        // Nor does turning the weight off with the reps still on the counter (the release
        // auto-log, with the Auto-Complete timer Off).
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 10))
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 10))
        delay(300)
        assertEquals(1, setsLogged())
        assertOnStep(0, "Bench Press")

        // Once the weight is off, Next shows the squat step and sends its attachment.
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }

        // And its set logs as usual.
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2) delay(20) }
        assertEquals(2, setsLogged())
    }

    @Test
    fun `a step waiting to advance stays logged until the routine is started again`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })

        // Re-picking the same lifter is no switch: still nothing to log.
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id
        repo.switchUser(alexId)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())

        // A new run of the routine starts its first step afresh.
        daemonReports(weightOn = false)
        startRoutine()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        assertEquals(1, setsLogged())
    }

    @Test
    fun `switching lifters away and back keeps the step held for the lifter who logged it`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })

        switchTo("Bea")
        switchTo("Alex")
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())

        // Another lifter's set on that step is theirs to log.
        switchTo("Bea")
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.committedSetCountForTest() != 2L) delay(20) }
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a confirmed disengage sends the workout's attachment and starts it`() = withRepo {
        startRoutine()
        confirmOff.set(true)
        daemonReports(weightOn = true)
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Arms" || accessoriesSent() != listOf("ROPE")) delay(20)
        }
        assertOnStep(0, "Rope Pushdown")
        val types = commandTypes()
        assertTrue(types.indexOf("disable_weight") in 0 until types.indexOf("set_accessory"), "disable before the attachment: $types")
    }

    @Test
    fun `a queued workout started under load stays queued and keeps the current session`() = withRepo {
        startRoutine()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        repo.localEngine.queueWorkout(
            QueuedWorkoutPayload(userId = userId("Alex"), templateName = "Arms", blocks = armsBlocks())
        )
        repo.refreshAppState() // the kiosk shows the engine's queued workout
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)

        daemonReports(weightOn = true)
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.startQueuedWorkout() })
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
        assertEquals("Arms", repo.localEngine.getSessionState().queuedWorkout?.templateName)
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // Once the weight is off it starts, and only then leaves the queue: just after it shows (the
        // start clears the queue once it has applied), so wait for that rather than race it.
        daemonReports(weightOn = false)
        repo.startQueuedWorkout()
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Arms" || accessoriesSent() != listOf("ROPE")) delay(20)
        }
        withTimeout(5_000) { while (repo.localEngine.getSessionState().queuedWorkout != null) delay(20) }
    }

    @Test
    fun `a confirmed disengage sends the next step's attachment and advances`() = withRepo {
        startRoutine()
        confirmOff.set(true)
        daemonReports(weightOn = true)
        messages.clear()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1 || accessoriesSent() != listOf("BAR")) delay(20) }
        assertOnStep(1, "Front Squat")
        val types = commandTypes()
        assertTrue(types.indexOf("disable_weight") in 0 until types.indexOf("set_accessory"), "disable before the attachment: $types")
        assertTrue(messages.none { it == SET_LOGGED_WEIGHT_ON }, "nothing to tell: $messages")
    }

    /**
     * The weight reads on once, right as the next step's attachment is about to be sent (after the
     * advance found it off): what a Smart Handle press landing in between looks like.
     */
    private fun Harness.weightOnAtNextAttachmentSend(): AtomicBoolean {
        val flipped = AtomicBoolean(false)
        repo.beforeSetAccessoryForTest = {
            if (flipped.compareAndSet(false, true)) daemonReports(weightOn = true)
        }
        return flipped
    }

    @Test
    fun `a weight that reads on as the next attachment is sent holds the logged step`() = withRepo {
        startRoutine()
        val flipped = weightOnAtNextAttachmentSend()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertTrue(flipped.get())
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // Held: another tap logs nothing.
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())

        // Once the weight is off, Next shows the squat step and sends its attachment.
        repo.beforeSetAccessoryForTest = null
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
    }

    @Test
    fun `Next whose attachment send finds the weight on changes nothing`() = withRepo {
        startRoutine()
        val flipped = weightOnAtNextAttachmentSend()
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertTrue(flipped.get())
        assertOnStep(0, "Bench Press")
        assertEquals(emptyList<JsonObject>(), motorChanges())

        repo.beforeSetAccessoryForTest = null
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
    }

    /**
     * The weight reads on once, right after the next attachment was sent and before its weight is:
     * what a Smart Handle press landing in between looks like.
     */
    private fun Harness.weightOnAfterAttachmentSend(): AtomicBoolean {
        val attachmentSent = AtomicBoolean(false)
        val flipped = AtomicBoolean(false)
        repo.beforeSetAccessoryForTest = { attachmentSent.set(true) }
        repo.beforeSetWeightForTest = {
            if (attachmentSent.get() && flipped.compareAndSet(false, true)) daemonReports(weightOn = true)
        }
        return flipped
    }

    @Test
    fun `a weight that reads on just after the next attachment is sent is turned off`() = withRepo {
        // A logged set's advance.
        startRoutine()
        val flipped = weightOnAfterAttachmentSend()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertTrue(flipped.get())
        assertOnStep(0, "Bench Press")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
        // The squat's attachment isn't left under load while the bench step is shown.
        withTimeout(5_000) { while (disableRequests() < 1) delay(20) }

        // A workout start.
        repo.beforeSetAccessoryForTest = null
        repo.beforeSetWeightForTest = null
        daemonReports(weightOn = false)
        clearCommands()
        val disablesBefore = disableRequests()
        val flippedAtStart = weightOnAfterAttachmentSend()
        assertEquals(
            listOf(WEIGHT_ON_NOT_CHANGED),
            messagesFrom(1) {
                repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
            }
        )
        assertTrue(flippedAtStart.get())
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        withTimeout(5_000) { while (accessoriesSent() != listOf("ROPE")) delay(20) }
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
        withTimeout(5_000) { while (disableRequests() <= disablesBefore) delay(20) }
    }

    @Test
    fun `an attachment sent for a step that isn't shown is put back once the weight is off`() = withRepo {
        startRepo()
        startRoutine()
        weightOnAfterAttachmentSend()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        // The squat's bar reached the motor: the bench's handles are declared and owed again.
        assertEquals(listOf("BAR"), accessoriesSent())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        assertEquals("HANDLES", repo.pendingAttachmentResendForTest())
        repo.beforeSetAccessoryForTest = null
        repo.beforeSetWeightForTest = null
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().size >= 2 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("BAR", "HANDLES"), accessoriesSent())
        assertEquals(null, repo.pendingAttachmentResendForTest())
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a set of the same exercise and load still advances if the weight comes on during the send`() = withRepo {
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Bench",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(WorkoutBlockItem(exerciseId = bench.id, sets = 2, targetReps = 10, targetWeightLb = 30.0))
                    )
                )
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Bench" || commands("set_weight").isEmpty()) delay(20)
        }
        // The daemon has the step's load: the next set changes nothing.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, targetWeightLb = 30.0))
        val flipped = AtomicBoolean(false)
        repo.beforeSetAccessoryForTest = {
            if (flipped.compareAndSet(false, true)) {
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, targetWeightLb = 30.0))
            }
        }
        messages.clear()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.committedSetCountForTest() != 1L) delay(20) }
        assertTrue(flipped.get())
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        assertTrue(messages.none { it == SET_LOGGED_WEIGHT_ON }, "nothing to tell: $messages")
        assertEquals(0, disableRequests())
    }

    @Test
    fun `the next step's attachment is sent before the step is shown`() = withRepo {
        startRoutine()
        // The step shown as each attachment is sent.
        val shownAtSend = Collections.synchronizedList(mutableListOf<Int>())
        repo.beforeSetAccessoryForTest = { shownAtSend += repo.uiStateFlow.value.currentStepIdx }

        // A logged set's advance.
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1 || accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf(0), shownAtSend.toList())

        // Next.
        repo.stepRoutine(1)
        assertOnStep(2, "Rope Pushdown")
        assertEquals(listOf(0, 1), shownAtSend.toList())
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR", "ROPE")) delay(20) }

        // A workout start.
        val templates = Collections.synchronizedList(mutableListOf<String?>())
        repo.beforeSetAccessoryForTest = { templates += repo.uiStateFlow.value.activeTemplateName }
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeTemplateName != "Arms") delay(20) }
        assertEquals(listOf<String?>("Mixed"), templates.toList())
    }

    @Test
    fun `Next under load that can't confirm the weight off changes nothing`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertTrue(disableRequests() > 0, "the weight must be turned off first")
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    @Test
    fun `an exercise pick or a workout start under load changes nothing`() = withRepo {
        startRoutine()
        val steps = repo.uiStateFlow.value.routineSteps
        daemonReports(weightOn = true)
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.selectFreeExercise(squat) })
        assertOnStep(0, "Bench Press")
        assertSame(steps, repo.uiStateFlow.value.routineSteps)

        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        val template = WorkoutTemplate(
            id = "",
            userId = repo.uiStateFlow.value.users.first().id,
            name = "Arms",
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(WorkoutBlockItem(exerciseId = pushdown.id, sets = 1, targetReps = 10, targetWeightLb = 30.0))
                )
            )
        )
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.startWorkoutTemplate(template) })
        assertOnStep(0, "Bench Press")
        assertSame(steps, repo.uiStateFlow.value.routineSteps)
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    /**
     * Runs the repository's own connection watchers too (the harness only starts the daemon link),
     * so it sees the hardware connected, as the app does.
     */
    private suspend fun Harness.startRepo() {
        repo.start()
        withTimeout(5_000) { while (!repo.uiStateFlow.value.hardwareConnected) delay(20) }
        delay(300) // the start's own state refresh is done
    }

    /** The daemon link drops: no link is left to carry a motor command. */
    private suspend fun Harness.dropLink() {
        repo.localDaemon.stop()
        withTimeout(5_000) {
            while (repo.localDaemon.connected.value || repo.uiStateFlow.value.hardwareConnected) delay(20)
        }
    }

    private suspend fun Harness.restoreLink() {
        repo.localDaemon.start()
        withTimeout(5_000) {
            while (!repo.localDaemon.connected.value || !repo.uiStateFlow.value.hardwareConnected) delay(20)
        }
    }

    @Test
    fun `a step change no link carried while the hardware was connected is held`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())

        // Held: another tap logs nothing and says why.
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        // Next can't reach the motor either.
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The link is back: a tap no longer says the motor can't be reached.
        restoreLink()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        // The weight reads off: Next shows the squat step and sends its attachment.
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent().lastOrNull() != "BAR") delay(20) }
    }

    @Test
    fun `a workout start that can't reach the motor leaves no empty session behind`() = withRepo {
        startRepo()
        startRoutine()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val sessionsBefore = repo.localEngine.listSessions(userId("Alex")).map { it.id }
        dropLink()
        assertEquals(
            listOf(MOTOR_UNREACHABLE_NOT_CHANGED),
            messagesFrom(1) {
                repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
            }
        )
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
        // The start made a session before its send failed; it's gone, not left open in History.
        assertEquals(sessionsBefore, repo.localEngine.listSessions(userId("Alex")).map { it.id })
    }

    @Test
    fun `a held step keeps its own target weight when its weight reached no link`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepWeight(5.0)
        assertEquals(35.0, repo.telemetryFlow.value.targetWeightLb)
        // The next step's attachment goes out, then the link drops before its weight.
        val dropped = AtomicBoolean(false)
        repo.beforeSetWeightForTest = { if (dropped.compareAndSet(false, true)) repo.localDaemon.stop() }
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(35.0, repo.telemetryFlow.value.targetWeightLb)
    }

    /**
     * Telemetry from the daemon, as it streams it, until [done] or the time runs out. [linkLost]:
     * the daemon's frames while its motor board link is down.
     */
    private suspend fun Harness.streamFrames(
        weightOn: Boolean,
        forMs: Long,
        linkLost: Boolean = false,
        done: () -> Boolean = { false }
    ) {
        val until = System.currentTimeMillis() + forMs
        while (!done() && System.currentTimeMillis() < until) {
            daemonReports(weightOn, linkLost = linkLost)
            delay(50)
        }
    }

    @Test
    fun `a link that comes back with the weight off gets the attachment shown once`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }

        dropLink()
        restoreLink()
        clearCommands()
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("BAR"), accessoriesSent())
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
    }

    @Test
    fun `a link that comes back with the weight on gets no attachment`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        restoreLink()
        clearCommands()
        streamFrames(weightOn = true, forMs = 1_000)
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    @Test
    fun `a step shown during a long outage gets its attachment once the weight is off after the link is back`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Bench Press", "Front Squat"))
        dropLink()
        delay(700) // longer than the grace: no motor is expected any more
        // Next to a step with the same attachment goes through with no link to carry it.
        repo.stepRoutine(1)
        assertOnStep(1, "Bench Press")
        assertEquals("HANDLES", repo.pendingAttachmentResendForTest())

        restoreLink()
        // Under load: the attachment waits.
        streamFrames(weightOn = true, forMs = 1_000)
        assertEquals(emptyList<JsonObject>(), motorChanges())
        // The weight reads off: the attachment shown goes out, once.
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 500)
        streamFrames(weightOn = true, forMs = 200)
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("HANDLES"), accessoriesSent())
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
        assertEquals(null, repo.pendingAttachmentResendForTest())
    }

    @Test
    fun `a step change that sends its own attachment leaves nothing to resend`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        restoreLink()
        clearCommands()
        // The link is back with no frame yet: the attachment shown is owed.
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "HANDLES") delay(20) }

        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        assertEquals(null, repo.pendingAttachmentResendForTest())
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("BAR"), accessoriesSent())
    }

    @Test
    fun `a link that comes back mid-set keeps the attachment the lifter picked`() = withRepo {
        startRepo()
        startRoutine()
        // Bench defaults to HANDLES; the lifter picks the rope.
        repo.setAccessory("ROPE")
        dropLink()
        restoreLink()
        clearCommands()
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "ROPE") delay(20) }

        streamFrames(weightOn = true, forMs = 500)
        assertEquals(emptyList<JsonObject>(), motorChanges())
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("ROPE"), accessoriesSent())

        // A step change with its own attachment replaces the pick.
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        dropLink()
        restoreLink()
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "BAR") delay(20) }
    }

    @Test
    fun `with no motor at all a routine still steps through`() = withRepo {
        // No daemon link has carried anything or been seen by the repository this run.
        repo.localDaemon.stop()
        withTimeout(5_000) { while (repo.localDaemon.connected.value) delay(20) }
        startRoutine(viaMotor = false)
        messages.clear()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2) delay(20) }
        assertOnStep(2, "Rope Pushdown")
        assertEquals(1, setsLogged())
        delay(150)
        assertEquals(emptyList<String>(), messages.toList())
    }

    @Test
    fun `with the weight off Next applies at once`() = withRepo {
        startRoutine()
        repo.stepRoutine(1)
        // Synchronously, as before: nothing to wait for.
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(0, disableRequests())
        assertTrue("disable_weight" !in commandTypes())
    }

    @Test
    fun `a later pick supersedes one still waiting for the weight`() = withRepo {
        startRoutine()
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }

        // Neither can confirm the weight off: only the later one says so.
        daemonReports(weightOn = true)
        messagesFrom(1) {
            repo.selectFreeExercise(squat)
            repo.selectFreeExercise(pushdown)
        }
        delay(400) // the earlier pick's wait has ended too
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messages.toList())
        assertOnStep(0, "Bench Press")

        // Both wait for the weight to go off; only the later one applies. The weight goes off
        // only once both are waiting, so the earlier pick can't finish before the later one is
        // made (on a slow runner it otherwise could, and then sending both would be correct).
        repo.selectFreeExercise(squat)
        repo.selectFreeExercise(pushdown)
        daemonReports(weightOn = false)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.name != "Rope Pushdown") delay(20) }
        delay(400)
        assertEquals("Rope Pushdown", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals(listOf("ROPE"), accessoriesSent())
    }

    @Test
    fun `the Auto-Complete timer counts down after a V1 weight off and logs the counted reps`() = withRepo {
        startRepo()
        repo.setAutoCompleteTimerSec(3)
        assertEquals(3, repo.uiStateFlow.value.autoCompleteTimerSec)
        // As recorded on a V1: the board zeroes its rep counter in the weight-off frame.
        listOf(0 to true, 2 to true, 3 to true, 4 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        assertEquals(4, repo.setRepCountFlow.value)
        assertTrue(repo.uiStateFlow.value.autoCompleteCountdown != null, "the weight-off countdown must start")

        // Frames keep coming while it runs out; it then logs the held count, not 0 or a prompt.
        withTimeout(8_000) {
            while (setsLogged() == 0) {
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0))
                delay(100)
            }
        }
        val ui = repo.uiStateFlow.value
        val logs = repo.localEngine.listSessions(userId("Alex"))
            .first { it.id == ui.sessionState.activeSessionId }.setLogs
        assertEquals(listOf(4), logs.map { it.repsCompleted })
    }

    @Test
    fun `a step change declares the next attachment before it sends it`() = withRepo {
        startRoutine()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
    }

    @Test
    fun `a held step change declares nothing new`() = withRepo {
        startRoutine()
        // Next under load that can't confirm the weight off: not shown, nothing sent or declared.
        daemonReports(weightOn = true)
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        // A set logged under load is held on its step too.
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(emptyList<String>(), attachmentCommands())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
    }

    @Test
    fun `a step change no link carried puts the shown step's declaration back`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
    }

    @Test
    fun `a reconnect declares the step shown first, then resends its attachment once the weight is off`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Bench Press", "Front Squat"))
        dropLink()
        delay(700) // longer than the grace: the step changes with no link to carry its attachment
        repo.stepRoutine(1)
        assertOnStep(1, "Bench Press")
        clearCommands()

        restoreLink()
        // The new socket's first command is the declaration, before any frame.
        withTimeout(5_000) { while (commandTypes().isEmpty()) delay(20) }
        assertEquals("expect_accessory", commandTypes().first())
        assertEquals(listOf("HANDLES"), declarations())
        // Under load nothing more; once the weight reads off, the owed attachment follows.
        streamFrames(weightOn = true, forMs = 500)
        assertEquals(listOf("expect:HANDLES"), attachmentCommands())
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
    }

    @Test
    fun `after a long outage a step with another attachment is held until the motor can be told`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Bench Press", "Front Squat"))
        dropLink()
        delay(700) // longer than the grace: no motor is expected any more
        // The daemon may still expect and have the handles: the bar step isn't shown, and the
        // lifter is told it needs the motor back (not just to try again).
        assertEquals(listOf(ATTACHMENT_CHANGE_NEEDS_MOTOR), messagesFrom(1) { repo.stepRoutine(2) })
        assertOnStep(0, "Bench Press")
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        // Nor after a set logged on the step before it: logged once, held, and told why.
        repo.stepRoutine(1)
        assertOnStep(1, "Bench Press")
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(1, "Bench Press")
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The link is back and the weight reads off: Next declares the bar, then sends it.
        restoreLink()
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        clearCommands()
        repo.stepRoutine(1)
        assertOnStep(2, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
    }

    @Test
    fun `a handle press as the link comes back after a held attachment change keeps the step the daemon has`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine()
        dropLink()
        delay(700) // longer than the grace: no motor is expected any more
        // Next to the bar step is held: the daemon still expects and has the handles.
        assertEquals(listOf(ATTACHMENT_CHANGE_NEEDS_MOTOR), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        clearCommands()

        // A Smart Handle press: the daemon streams weight-on frames on the handles from the moment
        // the link is back, before the kiosk's declaration or any attachment can reach it.
        val engaged = AtomicBoolean(true)
        coroutineScope {
            val press = launch {
                while (!repo.localDaemon.connected.value) delay(5)
                streamFrames(weightOn = true, forMs = 10_000) { !engaged.get() }
            }
            restoreLink()
            delay(300)
            // Still the handles step, as the daemon has it, and Next under load changes nothing.
            assertOnStep(0, "Bench Press")
            assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
            assertOnStep(0, "Bench Press")
            assertEquals(emptyList<JsonObject>(), motorChanges())
            // The reconnect declared the step shown, nothing else.
            withTimeout(5_000) { while (attachmentCommands().isEmpty()) delay(20) }
            assertEquals(listOf("expect:HANDLES"), attachmentCommands())
            assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
            assertEquals(0, setsLogged())
            engaged.set(false)
            press.join()
        }

        // The weight reads off: the owed handles go out, then Next declares the bar and sends it.
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
        clearCommands()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
        assertEquals(0, setsLogged())
    }

    @Test
    fun `with no Tonal ever seen a step with another attachment still applies after the grace`() = withRepo {
        repo.motorLinkGraceMs = 300L
        repo.localDaemon.stop()
        withTimeout(5_000) { while (repo.localDaemon.connected.value) delay(20) }
        startRoutine(viaMotor = false)
        delay(700)
        messages.clear()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        delay(150)
        assertEquals(emptyList<String>(), messages.toList())
    }

    @Test
    fun `the first connect declares the exercise shown, then sends its attachment once the weight is off`() = withRepo {
        // Free Lift on the library's first exercise: a declaration the daemon kept from before a
        // restart is replaced by what the kiosk shows.
        val shown = repo.uiStateFlow.value.activeExercise!!.accessory
        startRepo()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        assertEquals(listOf<String?>(shown), declarations())
        assertEquals(shown, repo.pendingAttachmentResendForTest())
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("expect:$shown", "set:$shown"), attachmentCommands())
        assertEquals(null, repo.pendingAttachmentResendForTest())
    }

    /**
     * The daemon streams telemetry over its socket while [body] runs, as the real one does, so it
     * goes through the kiosk's own telemetry path: the accessory gate lets a lifter's pick out only
     * once a fresh frame, from a connection whose first frame has been reconciled, shows the weight
     * off. [body] starts once a few such frames are in. [accessory]: the attachment the frames report.
     */
    private suspend fun Harness.whileDaemonStreams(weightOn: Boolean, accessory: String = "HANDLES", body: suspend () -> Unit) {
        coroutineScope {
            val stream = launch {
                while (true) {
                    daemonSends("""{"type":"telemetry","weight_enabled":$weightOn,"accessory":"$accessory"}""")
                    delay(30)
                }
            }
            try {
                withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
                delay(200)
                body()
            } finally {
                stream.cancel()
            }
        }
    }

    @Test
    fun `the lifter's attachment pick is declared`() = withRepo {
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            repo.setAccessory("ROPE")
            withTimeout(5_000) { while (accessoriesSent() != listOf("ROPE")) delay(20) }
            assertEquals(listOf("expect:ROPE", "set:ROPE"), attachmentCommands())
        }
    }

    @Test
    fun `finishing the workout clears the declaration`() = withRepo {
        startRoutine()
        repo.finishWorkout()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        assertEquals(listOf<String?>(null), declarations())
        assertEquals(true to null, repo.localDaemon.accessoryDeclaration())
    }

    /** A one-set block of [exerciseId] at [weightLb], with the routine item's [accessory] pick (null: none). */
    private fun itemBlock(exerciseId: String, accessory: String? = null, weightLb: Double = 30.0, sets: Int = 1) = WorkoutBlock(
        blockType = "STRAIGHT_SET",
        restSeconds = 60,
        items = listOf(
            WorkoutBlockItem(exerciseId = exerciseId, sets = sets, targetReps = 10, targetWeightLb = weightLb, accessory = accessory)
        )
    )

    @Test
    fun `step changes send and declare the attachment each step uses`() = withRepo {
        // Alex defaults to the rope; the first and last routine items pick their own attachment.
        repo.localEngine.setPreferredAccessory(userId("Alex"), "ROPE")
        repo.refreshAppState()
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Picks",
                blocks = listOf(itemBlock(bench.id, "BAR"), itemBlock(bench.id), itemBlock(squat.id, "HANDLES"))
            )
        )
        // The first item's pick, not the bench's handles or Alex's rope.
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Picks" || accessoriesSent() != listOf("BAR")) delay(20)
        }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())

        // The same exercise next, on Alex's default: another attachment, so the logged set's advance
        // declares and sends it before the step shows.
        clearCommands()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        assertEquals(listOf("expect:ROPE", "set:ROPE"), attachmentCommands())

        // Next: the squat item's pick.
        clearCommands()
        repo.stepRoutine(1)
        assertOnStep(2, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("HANDLES")) delay(20) }
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
    }

    @Test
    fun `the next set's load is compared within the daemon's weight range`() = withRepo {
        // The daemon caps resistance at 60 lb; the routine asks for 70 on both sets.
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":60}""")
        startRepo()
        withTimeout(5_000) { while (repo.uiStateFlow.value.weightLimits.maxLb != 60.0) delay(20) }
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "", userId = userId("Alex"), name = "Capped", blocks = listOf(itemBlock(bench.id, weightLb = 70.0, sets = 2)))
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Capped" || commands("set_weight").isEmpty()) delay(20)
        }
        assertEquals(60.0, commands("set_weight").last()["weight_lb"]!!.jsonPrimitive.double)

        // Lifted at the capped load and logged with the weight still on: the next set's load is the
        // same once capped, so it advances without turning the weight off.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, targetWeightLb = 60.0))
        messages.clear()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        delay(150)
        assertTrue(messages.none { it == SET_LOGGED_WEIGHT_ON }, "nothing to tell: $messages")
        assertEquals(0, disableRequests())
    }

    @Test
    fun `finishing a routine on another attachment declares the free lift's until it goes out`() = withRepo {
        startRepo()
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "", userId = userId("Alex"), name = "Bar bench", blocks = listOf(itemBlock(bench.id, "BAR")))
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Bar bench" || accessoriesSent() != listOf("BAR")) delay(20)
        }
        clearCommands()

        // Back to a free lift of the bench, on its own handles: declared, and held until telemetry
        // confirms the weight off.
        repo.finishWorkout()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        assertEquals(listOf<String?>("HANDLES"), declarations())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        delay(300)
        assertEquals(emptyList<String>(), accessoriesSent())
        whileDaemonStreams(weightOn = false) {
            withTimeout(5_000) { while (accessoriesSent() != listOf("HANDLES")) delay(20) }
        }
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
    }

    @Test
    fun `a button engage held for a syncing attachment says so and is no cutout`() = withRepo {
        startRepo()
        startRoutine()
        val held = messagesFrom(1) {
            daemonSends(
                """{"type":"safety_event","reason":"ACCESSORY_PENDING","source":"button",""" +
                    """"expected_accessory":"BAR","active_accessory":"HANDLES","message":"Refused","timestamp":1.0}"""
            )
        }
        assertEquals(listOf(ACCESSORY_PENDING_MESSAGE), held)
        assertNull(repo.uiStateFlow.value.safetyEvent)
        // The workout carries on: its next step still applies.
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")

        // A real cutout is handled as before.
        daemonSends("""{"type":"safety_event","reason":"BAR_TILT","delta":30.0,"timestamp":2.0}""")
        withTimeout(5_000) { while (repo.uiStateFlow.value.safetyEvent == null) delay(20) }
        assertEquals("BAR_TILT", repo.uiStateFlow.value.safetyEvent?.reason)
    }

    @Test
    fun `an error reply to a declaration is harmless`() = withRepo {
        startRepo()
        rejectExpectAccessory.set(true)
        startRoutine()
        messages.clear()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        delay(300) // room for the error reply to arrive
        assertEquals(emptyList<String>(), messages.toList())
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
    }

    // --- require_disengaged: the daemon refuses a load the kiosk makes while the weight is engaged ---

    private val refusedMessages = setOf(LOAD_REFUSED_WEIGHT_ON, LOAD_REFUSED_MOTOR_LINK)

    @Test
    fun `loads the kiosk makes go out with require_disengaged, the lifter's own adjustments without it`() = withRepo {
        startRepo()
        startRoutine()
        // Next, a logged set's advance, a free-lift pick and a workout start: each one's attachment
        // and weight ask the daemon to refuse them if the weight is engaged by the time they run.
        repo.stepRoutine(1)
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2 || accessoriesSent().size < 2) delay(20) }
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" })
        withTimeout(5_000) { while (accessoriesSent().size < 3) delay(20) }
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Arms" || accessoriesSent().size < 4) delay(20)
        }
        assertEquals(listOf("BAR", "ROPE", "BAR", "ROPE"), accessoriesSent())
        assertTrue(commands("set_weight").size >= 3, "each step's weight: ${motorLog()}")
        assertTrue(motorChanges().all { it.requiresDisengaged() }, "all flagged: ${motorLog()}")
        // A daemon from before require_disengaged ignores it and never answers; nor does a newer
        // one when it takes a load: nothing is owed and nothing said.
        delay(300)
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
        assertTrue(messages.none { it in refusedMessages }, "$messages")

        // The lifter's own +/-, mode and modifier buttons and attachment pick adjust the lift in
        // hand: never flagged.
        clearCommands()
        repo.stepWeight(5.0)
        repo.setDynamicMode("eccentric")
        repo.stepModifierPct(5)
        withTimeout(5_000) { while (commands("set_weight").size < 3) delay(20) }
        whileDaemonStreams(weightOn = false, accessory = "ROPE") {
            repo.setAccessory("HANDLES")
            withTimeout(5_000) { while (accessoriesSent() != listOf("HANDLES")) delay(20) }
        }
        assertEquals(4, motorChanges().size, motorLog().toString())
        assertTrue(motorChanges().none { it.requiresDisengaged() }, "none flagged: ${motorLog()}")
    }

    @Test
    fun `a step change the daemon refuses under load stays shown and loads once the weight is off`() = withRepo {
        startRepo()
        startRoutine()
        // A handle press engaged the weight just before the squat step's bar and weight ran: the
        // daemon refuses both. The step was shown as they went out and stays; its bar stays declared
        // (the daemon holds a button press until it lands) and is owed with its weight. One message.
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(1, "Front Squat")
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        awaitOwedWeight(30.0)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())

        // Nothing more while the weight is on.
        refuseLoads.set(null)
        streamFrames(weightOn = true, forMs = 1_500)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())

        // The weight is off: the bar and the step's weight go out again, once each, still flagged.
        streamFrames(weightOn = false, forMs = 5_000) { motorLog().size >= 4 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(
            listOf("set_accessory:BAR!", "set_weight:30.0!", "set_accessory:BAR!", "set_weight:30.0!"),
            motorLog()
        )
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
        assertOnStep(1, "Front Squat")
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messages.toList())
    }

    @Test
    fun `a step change refused while the motor board link is down loads once the link is back`() = withRepo {
        startRepo()
        startRoutine()
        // The board link dropped just before the squat step's bar and weight ran.
        refuseLoads.set(LOAD_REFUSED_LINK_LOST)
        assertEquals(listOf(LOAD_REFUSED_MOTOR_LINK), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(1, "Front Squat")
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        awaitOwedWeight(30.0)

        // While the daemon reports the link down (and the weight off) nothing is sent again, past
        // any backoff, and Next can't load another step either.
        refuseLoads.set(null)
        streamFrames(weightOn = false, forMs = 2_000, linkLost = true)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(1, "Front Squat")
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        assertEquals(30.0, repo.owedWeightForTest())

        // The link is back with the weight off: the squat step's bar and weight go out.
        streamFrames(weightOn = false, forMs = 5_000) { motorLog().size >= 4 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(
            listOf("set_accessory:BAR!", "set_weight:30.0!", "set_accessory:BAR!", "set_weight:30.0!"),
            motorLog()
        )
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `while the daemon reports its motor board link down a step change and a logged set's advance wait`() = withRepo {
        startRepo()
        startRoutine()
        daemonReports(weightOn = false, linkLost = true)
        // It would refuse the step's load (LINK_LOST): nothing is sent, declared or shown.
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        // Held for the motor, and still told so: the daemon's link is up, the board's isn't.
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        assertEquals(emptyList<JsonObject>(), motorChanges())
        assertEquals(emptyList<String>(), attachmentCommands())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())

        // The board link is back: Next shows the squat step and sends its bar.
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
    }

    private val lateRefusals = listOf(
        """{"type":"error","code":"ENGAGED","command":"set_accessory","message":"Refused: weight is engaged"}""",
        """{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}"""
    )

    @Test
    fun `a refusal that comes in after a newer change leaves that change alone`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepRoutine(1)
        repo.stepRoutine(1)
        assertOnStep(2, "Rope Pushdown")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR", "ROPE")) delay(20) }
        // The daemon's telemetry shows the rope step's attachment and load when a refusal comes in
        // (a reply names no request: it can only be an earlier load's).
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"ROPE","target_weight_lb":30.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "ROPE") delay(20) }
        messages.clear()
        clearCommands()
        lateRefusals.forEach { daemonSends(it) }
        delay(300)
        // Nothing rolls back or is owed, nobody is told, and the squat's bar doesn't go out again.
        assertOnStep(2, "Rope Pushdown")
        assertEquals(true to "ROPE", repo.localDaemon.accessoryDeclaration())
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
        assertTrue(messages.none { it in refusedMessages }, "$messages")
        streamFrames(weightOn = false, forMs = 1_500)
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The lifter's own weight since replaces the last flagged one: a refusal owes nothing.
        repo.stepWeight(5.0)
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
        daemonSends(lateRefusals[1])
        delay(300)
        assertNull(repo.owedWeightForTest())
        assertTrue(messages.none { it in refusedMessages }, "$messages")
    }

    @Test
    fun `a refusal that comes in while a newer change is on its way owes that change's own attachment`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepRoutine(1)
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"BAR","target_weight_lb":30.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "BAR") delay(20) }
        repo.stepRoutine(1)
        assertOnStep(2, "Rope Pushdown")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR", "ROPE")) delay(20) }
        clearCommands()
        // The daemon still reports the bar: this refusal may be the rope's. The rope step stays,
        // its own attachment is owed; the squat's bar is never put back.
        daemonSends(lateRefusals[0])
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() == null) delay(20) }
        assertEquals("ROPE", repo.pendingAttachmentResendForTest())
        assertEquals(true to "ROPE", repo.localDaemon.accessoryDeclaration())
        assertOnStep(2, "Rope Pushdown")
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("ROPE"), accessoriesSent())
        assertTrue(commands("set_accessory").all { it.requiresDisengaged() })
    }

    @Test
    fun `after a refusal the kiosk's engage sends the owed attachment and weight ahead of the enable`() = withRepo {
        startRepo()
        startRoutine()
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        refuseLoads.set(null)
        // The motor still has the bench's handles and weight. WEIGHT ON from the kiosk: the set
        // must start on the squat step's bar and weight, never on what the motor kept.
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            repo.toggleWeight()
            withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
        }
        val log = motorLog()
        val enableAt = log.indexOf("enable_weight")
        assertTrue(log.indexOfFirst { it.startsWith("set_accessory:BAR") } in 0 until enableAt, "$log")
        assertTrue(log.indexOfFirst { it.startsWith("set_weight:30.0") } in 0 until enableAt, "$log")
        assertTrue(log.none { it.startsWith("set_accessory:") && !it.startsWith("set_accessory:BAR") }, "$log")
    }

    @Test
    fun `an attachment the accessory gate sends by itself that the daemon refuses is owed again`() = withRepo {
        startRepo()
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "", userId = userId("Alex"), name = "Bar bench", blocks = listOf(itemBlock(bench.id, "BAR")))
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Bar bench" || accessoriesSent() != listOf("BAR")) delay(20)
        }
        clearCommands()
        // Back to a free lift of the bench, on its own handles: held until the weight reads off.
        repo.finishWorkout()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        messages.clear()
        // The motor still has the bar. The gate sends the handles on a fresh weight-off frame; a
        // handle press got there first and the daemon refuses them: still owed and declared.
        whileDaemonStreams(weightOn = false, accessory = "BAR") {
            withTimeout(5_000) { while (LOAD_REFUSED_WEIGHT_ON !in messages) delay(20) }
            assertEquals("HANDLES", repo.pendingAttachmentResendForTest())
            assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
            assertEquals(listOf("HANDLES"), accessoriesSent())
            // After the backoff they go out again, and are taken.
            refuseLoads.set(null)
            withTimeout(5_000) { while (accessoriesSent().size < 2) delay(20) }
            delay(300)
        }
        assertEquals(listOf("HANDLES", "HANDLES"), accessoriesSent())
        assertTrue(motorChanges().all { it.requiresDisengaged() }, motorLog().toString())
        assertNull(repo.pendingAttachmentResendForTest())
    }

    @Test
    fun `a refusal back before the thread that sent the weight is past the send is still owed`() = withRepo {
        startRepo()
        startRoutine()
        // The daemon refuses a flagged load before it even queues it, so on loopback the reply can
        // be in while the thread that sent the weight is still at the send. Here that thread stalls
        // there until the reply is in: a weight the kiosk suggests (the overload pill, the
        // companion), sent off any lock.
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        repo.afterWeightSentForTest = { Thread.sleep(300) }
        assertEquals(
            listOf(LOAD_REFUSED_WEIGHT_ON),
            messagesFrom(1) { assertEquals(MotorSend.SENT, repo.setWeight(50.0, allowWhileEngaged = false)) }
        )
        assertEquals(50.0, repo.owedWeightForTest())

        // The owed weight the kiosk's engage carries ahead of its enable (under the accessory gate's
        // lock), refused again just as fast: still owed, not lost.
        repeat(3) {
            daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES"}""")
            delay(30)
        }
        withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
        delay(100)
        clearCommands()
        repo.toggleWeight()
        withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
        val log = motorLog()
        assertEquals("set_weight:50.0!", log[log.indexOf("enable_weight") - 1], "$log")
        delay(300) // room for the refusal to be handled
        assertEquals(50.0, repo.owedWeightForTest())
    }

    @Test
    fun `a refusal behind an earlier change the last frame predates owes what is shown`() = withRepo {
        startRepo()
        val ex = repo.uiStateFlow.value.exercises
        val squat = ex.first { it.name == "Front Squat" }.id
        val bench = ex.first { it.name == "Bench Press" }.id
        // The bar at 30, the handles at 40, the bar at 30 again.
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Swap",
                blocks = listOf(itemBlock(squat), itemBlock(bench, weightLb = 40.0), itemBlock(squat))
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Swap" || commands("set_weight").isEmpty()) delay(20)
        }
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"BAR","target_weight_lb":30.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "BAR") delay(20) }
        delay(100)
        clearCommands()
        // Next twice within one frame: the daemon takes the handles step's attachment and load, a
        // handle press engages the weight, and it refuses the second bar step's. Its last frame
        // still shows the bar at 30, from before the handles went on.
        repo.stepRoutine(1)
        withTimeout(5_000) { while (motorLog().size < 2) delay(20) }
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(2, "Front Squat")
        assertEquals(listOf("set_accessory:HANDLES!", "set_weight:40.0!", "set_accessory:BAR!", "set_weight:30.0!"), motorLog())
        // The motor has the handles at 40, whatever that frame says: the bar and 30 are owed, and
        // the bar stays declared, so a button press is held until it lands.
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        awaitOwedWeight(30.0)
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())

        // The next frame shows the handles the daemon took, with the weight on: the kiosk's own
        // change arriving, not another client's. The gate still holds the bar for the kiosk's engage.
        daemonSends("""{"type":"telemetry","weight_enabled":true,"accessory":"HANDLES","target_weight_lb":40.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "HANDLES") delay(20) }
        delay(100)
        assertEquals("BAR", repo.heldAttachmentForTest())

        // The weight is off: the bar and 30 go out again, flagged.
        refuseLoads.set(null)
        clearCommands()
        whileDaemonStreams(weightOn = false, accessory = "HANDLES") {
            withTimeout(5_000) { while (motorLog().size < 2) delay(20) }
            delay(300)
        }
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a weight the kiosk suggests while the daemon reports its motor board link down is owed and said`() = withRepo {
        startRepo()
        startRoutine()
        daemonReports(weightOn = false, linkLost = true)
        // The overload pill (or the companion): not sent, since the daemon would refuse it, but owed
        // and said, as if the daemon had refused it with LINK_LOST.
        assertEquals(
            listOf(LOAD_REFUSED_MOTOR_LINK),
            messagesFrom(1) { assertEquals(MotorSend.NO_LINK, repo.setWeight(50.0, allowWhileEngaged = false)) }
        )
        assertEquals(50.0, repo.owedWeightForTest())
        // A coach action just after replaces it (from the 25 lb the daemon's frame shows); the lifter
        // was just told.
        assertEquals(
            emptyList<String>(),
            messagesFrom(0) { repo.executeCoachAction(CoachSuggestedAction(type = "set_weight_delta", deltaLb = 10.0)) }
        )
        assertEquals(35.0, repo.owedWeightForTest())
        streamFrames(weightOn = false, forMs = 1_500, linkLost = true)
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The link is back with the weight off: the newest goes out, once, flagged.
        streamFrames(weightOn = false, forMs = 5_000) { motorChanges().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("set_weight:35.0!"), motorLog())
        assertNull(repo.owedWeightForTest())
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a weight no link carried leaves the weight owed for the step shown owed`() = withRepo {
        startRepo()
        val ex = repo.uiStateFlow.value.exercises
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Mixed",
                blocks = listOf(
                    itemBlock(ex.first { it.name == "Bench Press" }.id),
                    itemBlock(ex.first { it.name == "Front Squat" }.id, weightLb = 40.0),
                    itemBlock(ex.first { it.name == "Rope Pushdown" }.id, weightLb = 50.0)
                )
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Mixed" || commands("set_weight").isEmpty()) delay(20)
        }
        // The squat step's bar and 40 are refused under load: both owed.
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        refuseLoads.set(null)
        assertEquals(40.0, repo.owedWeightForTest())

        // Next: the rope step's attachment goes out, then the link drops before its weight. The
        // squat step stays shown, and its 40 is still the weight owed.
        val dropped = AtomicBoolean(false)
        repo.beforeSetWeightForTest = { if (dropped.compareAndSet(false, true)) repo.localDaemon.stop() }
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertTrue(dropped.get())
        assertOnStep(1, "Front Squat")
        assertEquals(40.0, repo.owedWeightForTest())
        // Nor does a weight that no link carries replace it (the overload pill, say).
        assertEquals(MotorSend.NO_LINK, repo.setWeight(45.0, allowWhileEngaged = false))
        assertEquals(40.0, repo.owedWeightForTest())

        // The link is back with the weight off: the squat step's bar and 40 go out.
        restoreLink()
        clearCommands()
        streamFrames(weightOn = false, forMs = 5_000) { motorChanges().size >= 2 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:40.0!"), motorLog())
        assertNull(repo.owedWeightForTest())
        assertOnStep(1, "Front Squat")
    }
}
