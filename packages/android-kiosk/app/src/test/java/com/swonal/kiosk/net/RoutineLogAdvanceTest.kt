package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorBootOutcome
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Logging a routine set records it once and advances from the step that was logged; a tap made once
 * a set shows as logged is for the next set and is not lost.
 */
class RoutineLogAdvanceTest {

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
            { "id": "ex-pallof", "name": "Pallof Press", "muscleGroup": "Core", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": true, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-chop", "name": "Wood Chop", "muscleGroup": "Core", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": true, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    /**
     * A mock local daemon whose telemetry shows the weight off: the "No reps counted" prompt opens
     * only on live weight-off telemetry. It answers the keepalive ping with the frame, so the socket
     * stays up.
     */
    private fun weightOffDaemon(): NanoWSD = object : NanoWSD("127.0.0.1", 0) {
        override fun serveHttp(session: IHTTPSession): Response =
            newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")

        override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
            override fun onOpen() = send(WEIGHT_OFF_FRAME)
            override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = Unit
            override fun onMessage(message: WebSocketFrame?) {
                if (message?.textPayload?.contains("\"ping\"") == true) send(WEIGHT_OFF_FRAME)
            }
            override fun onPong(pong: WebSocketFrame?) = Unit
            override fun onException(exception: IOException?) = Unit
        }
    }.also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }

    /** With [liveWeightOff], the local daemon is [weightOffDaemon] and connected before [body] runs. */
    private fun withRepo(liveWeightOff: Boolean = false, body: suspend (repo: SwonalRepository) -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-routine-log-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mockDaemon = if (liveWeightOff) weightOffDaemon() else null
        val daemonUrl = mockDaemon?.let { "http://127.0.0.1:${it.listeningPort}" } ?: "http://127.0.0.1:9"
        val localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { daemonUrl },
            scope = scope,
            uiAliveCheck = { true }
        )
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val repo = SwonalRepository(
            prefs = SwonalPreferences(context),
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                if (mockDaemon != null) {
                    localDaemon.start()
                    withTimeout(15_000) {
                        while (!localDaemon.connected.value || localDaemon.lastLocalTelemetry.value == null) delay(20)
                    }
                }
                body(repo)
            }
        } finally {
            localDaemon.stop()
            scope.cancel()
            mockDaemon?.stop()
            tempDir.deleteRecursively()
        }
    }

    /** Starts a routine of [sets] Bench Press sets and waits for its session. */
    private suspend fun startRoutine(repo: SwonalRepository, sets: Int): Pair<String, String> {
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val benchId = ui.exercises.first { it.name == "Bench Press" }.id
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = alexId,
                name = "Bench",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(WorkoutBlockItem(exerciseId = benchId, sets = sets, targetReps = 10, targetWeightLb = 30.0))
                    )
                )
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null ||
                repo.uiStateFlow.value.routineSteps.size != sets
            ) delay(20)
        }
        return alexId to repo.uiStateFlow.value.sessionState.activeSessionId!!
    }

    @Test
    fun `logging a routine set records it and advances one step`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        repo.logCompletedSet(10)
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20)
        }
        val session = repo.localEngine.listSessions(alexId).first { it.id == sessionId }
        assertEquals(1, session.setLogs.size)
    }

    @Test
    fun `two quick Complete and Log Set taps log one set and advance one step`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        // Both taps are made while the first set is saving: its log waits, after the save and
        // before the advance, until the second tap is in. Otherwise a slow test thread could make
        // the second tap only once the routine has advanced, and that tap rightly logs the next step.
        val secondTapMade = CountDownLatch(1)
        repo.beforeLogSetAdvanceForTest = { secondTapMade.await(5, TimeUnit.SECONDS) }
        repo.logCompletedSet(10)
        repo.logCompletedSet(10)
        assertEquals(0L, repo.committedSetCountForTest(), "the first set showed as logged before the second tap")
        secondTapMade.countDown()
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.currentStepIdx == 0) delay(20)
        }
        // Give a second log, if one were (wrongly) running, time to commit and advance again.
        delay(500)
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        val session = repo.localEngine.listSessions(alexId).first { it.id == sessionId }
        assertEquals(1, session.setLogs.size)
    }

    @Test
    fun `a set counts as committed only after the routine has advanced`() = withRepo { repo ->
        startRoutine(repo, sets = 3)
        // Unconfined collectors run inline on the logging thread, so each records the count at
        // exactly the moment the log broadcasts the saved set and publishes the advance. A button
        // tap captures the count at that point; it must still be the old one, or the tap's own log
        // would pass its guard and log the next step as a second set.
        val atSaved = Collections.synchronizedList(mutableListOf<Long>())
        val atAdvance = Collections.synchronizedList(mutableListOf<Long>())
        val watchers = CoroutineScope(Dispatchers.Unconfined).launch {
            launch { repo.wsBroadcastFlow.collect { if (it.contains("\"set_logged\"")) atSaved += repo.committedSetCountForTest() } }
            launch { repo.uiStateFlow.collect { if (it.currentStepIdx == 1 && atAdvance.isEmpty()) atAdvance += repo.committedSetCountForTest() } }
        }
        try {
            repo.logCompletedSet(10)
            withTimeout(5_000) { while (repo.committedSetCountForTest() != 1L) delay(20) }
            assertEquals(listOf(0L), atSaved.toList())
            assertEquals(listOf(0L), atAdvance.toList())
            assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        } finally {
            watchers.cancel()
        }
    }

    /** Holds the logging thread in [hook] until [release]; [reached] counts down once it is there. */
    private class LogPause {
        val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)
        val hook: () -> Unit = {
            reached.countDown()
            released.await(5, TimeUnit.SECONDS)
        }
        fun release() = released.countDown()
    }

    private suspend fun loggedReps(repo: SwonalRepository): List<Int> =
        repo.localEngine.listSessions("u-alex").flatMap { s -> s.setLogs.map { it.repsCompleted } }

    @Test
    fun `a tap made once a Free Lift set shows as logged asks about the next set`() = withRepo(liveWeightOff = true) { repo ->
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty() && repo.uiStateFlow.value.activeExercise != null)
        val effects = CopyOnWriteArrayList<KioskEffect>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { repo.effectsFlow.collect { effects += it } }
        val pause = LogPause()
        repo.beforeLogSetFinishForTest = pause.hook
        try {
            repo.logCompletedSet(5)
            // Saved and broadcast; the log is still finishing (PRs, history) when the lifter taps again.
            assertTrue(pause.reached.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(5), loggedReps(repo))
            repo.logCompletedSet() // nothing counted for the next set: asks
            pause.release()
            withTimeout(15_000) { while (effects.none { it is KioskEffect.ConfirmReps }) delay(20) }
            assertEquals(listOf(5), loggedReps(repo))
        } finally {
            pause.release()
            collector.cancel()
        }
    }

    @Test
    fun `a tap made once a Free Lift set shows as logged logs the next set`() = withRepo { repo ->
        val pause = LogPause()
        repo.beforeLogSetFinishForTest = pause.hook
        try {
            repo.logCompletedSet(5)
            assertTrue(pause.reached.await(5, TimeUnit.SECONDS))
            repo.logCompletedSet(7)
            pause.release()
            withTimeout(5_000) { while (loggedReps(repo).size < 2) delay(20) }
            delay(300)
            assertEquals(listOf(5, 7), loggedReps(repo).sorted())
        } finally {
            pause.release()
        }
    }

    @Test
    fun `a tap made once the routine has advanced logs the next step`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        val pause = LogPause()
        repo.beforeLogSetFinishForTest = pause.hook
        try {
            repo.logCompletedSet(10)
            assertTrue(pause.reached.await(5, TimeUnit.SECONDS))
            assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
            repo.logCompletedSet(9) // the lifter sees step 2 and logs it
            pause.release()
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2) delay(20) }
            delay(300)
            assertEquals(2, repo.uiStateFlow.value.currentStepIdx)
            val session = repo.localEngine.listSessions(alexId).first { it.id == sessionId }
            assertEquals(listOf(10, 9), session.setLogs.sortedBy { it.setNumber }.map { it.repsCompleted })
        } finally {
            pause.release()
        }
    }

    @Test
    fun `a tap made before the routine advances does not log the next step`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        val pause = LogPause()
        repo.beforeLogSetAdvanceForTest = pause.hook
        try {
            repo.logCompletedSet(10)
            // Saved and broadcast, but step 1 still shows: this tap is for the set just saved.
            assertTrue(pause.reached.await(5, TimeUnit.SECONDS))
            assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
            repo.logCompletedSet(10)
            pause.release()
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx == 0) delay(20) }
            delay(500)
            assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
            val session = repo.localEngine.listSessions(alexId).first { it.id == sessionId }
            assertEquals(1, session.setLogs.size)
        } finally {
            pause.release()
        }
    }

    @Test
    fun `finish holds its workout from leaving it until it is complete`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        val engine = repo.localEngine
        val heldWhenLeft = kotlinx.coroutines.CompletableDeferred<Set<String>>()
        engine.beforeSessionStatePublishForTest = {
            if (engine.getSessionState().activeSessionId == null) heldWhenLeft.complete(engine.activeWorkoutGuard.heldIds())
        }
        repo.finishWorkout()
        assertEquals(setOf(sessionId), withTimeout(5_000) { heldWhenLeft.await() })
        engine.beforeSessionStatePublishForTest = null
        withTimeout(5_000) {
            while (engine.listSessions(alexId).first { it.id == sessionId }.completedAt == null) delay(20)
        }
        withTimeout(5_000) {
            while (engine.activeWorkoutGuard.heldIds().isNotEmpty()) delay(20)
        }
    }

    @Test
    fun `a remote finish holds its workout while it is active nowhere`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        val engine = repo.localEngine
        var heldMidFinish: Set<String>? = null
        var inProgressMidFinish: Set<String>? = null
        repo.afterRemoteFinishCommitForTest = {
            heldMidFinish = engine.activeWorkoutGuard.heldIds()
            inProgressMidFinish = engine.inProgressSessionIds()
        }
        assertTrue(repo.completeSessionUnlessLoaded(sessionId) is SwonalRepository.RemoteFinish.Completed)
        repo.afterRemoteFinishCommitForTest = null
        assertEquals(null, engine.getSessionState().activeSessionId)
        assertEquals(setOf(sessionId), heldMidFinish, "History can't delete or edit it mid-finish")
        assertEquals(setOf(sessionId), inProgressMidFinish, "a pull treats it as in progress mid-finish")
        assertTrue(engine.activeWorkoutGuard.heldIds().isEmpty(), "released once finished")
        assertTrue(engine.inProgressSessionIds().isEmpty())
        assertTrue(engine.listSessions(alexId).first { it.id == sessionId }.completedAt != null)
    }

    @Test
    fun `a remote finish stops holding its workout from pulls once its completion is saved`() = withRepo { repo ->
        val (_, sessionId) = startRoutine(repo, sets = 3)
        val engine = repo.localEngine
        // Read in the completion's hooks: saved, before the finish ends. Complete now, the workout is no
        // longer in progress, or a pull here would keep this kiosk's copy over a newer deletion from
        // another device and push that copy back with a higher revision.
        var inProgressOnceSaved: Set<String>? = null
        repo.sessionCompletedListener = { if (it.id == sessionId) inProgressOnceSaved = engine.inProgressSessionIds() }
        assertTrue(repo.completeSessionUnlessLoaded(sessionId) is SwonalRepository.RemoteFinish.Completed)
        repo.sessionCompletedListener = null
        assertEquals(emptySet<String>(), inProgressOnceSaved, "a pull treats the completed workout as in progress")
        assertTrue(engine.inProgressSessionIds().isEmpty())
    }

    @Test
    fun `a remote finish retried once the workout is complete holds nothing`() = withRepo { repo ->
        val (_, sessionId) = startRoutine(repo, sets = 3)
        val engine = repo.localEngine
        assertTrue(repo.completeSessionUnlessLoaded(sessionId) is SwonalRepository.RemoteFinish.Completed)
        // A phone retries the finish: the workout is complete and active nowhere. Held, a pull would
        // keep this kiosk's older copy over a newer History edit from another device, and push it back.
        var heldMidRetry: Set<String>? = null
        var inProgressMidRetry: Set<String>? = null
        repo.afterRemoteFinishCommitForTest = {
            heldMidRetry = engine.activeWorkoutGuard.heldIds()
            inProgressMidRetry = engine.inProgressSessionIds()
        }
        assertTrue(repo.completeSessionUnlessLoaded(sessionId) is SwonalRepository.RemoteFinish.Completed)
        repo.afterRemoteFinishCommitForTest = null
        assertEquals(emptySet<String>(), heldMidRetry, "History treats the completed workout as in progress")
        assertEquals(emptySet<String>(), inProgressMidRetry, "a pull treats the completed workout as in progress")
        assertTrue(engine.activeWorkoutGuard.heldIds().isEmpty())
        assertTrue(engine.inProgressSessionIds().isEmpty())
    }

    @Test
    fun `a pull reading mid-retry never sees the hold a remote finish retry drops`() = withRepo { repo ->
        val (_, sessionId) = startRoutine(repo, sets = 3)
        val engine = repo.localEngine
        assertTrue(repo.completeSessionUnlessLoaded(sessionId) is SwonalRepository.RemoteFinish.Completed)
        engine.inProgressSessionIds() // loaded before the race, so the reader below blocks on nothing else
        // A pull's in-progress read on another thread, right after the retry holds the workout and
        // before it finds nothing to take and drops that hold: it must not see the completed workout.
        var midRetry: Set<String>? = null
        val reader = Thread { midRetry = engine.inProgressSessionIds() }
        repo.afterRemoteFinishHoldForTest = {
            reader.start()
            // Until the read is done or waits for the lock the retry holds (no timing involved).
            while (reader.state != Thread.State.TERMINATED && reader.state != Thread.State.BLOCKED) Thread.yield()
        }
        assertTrue(repo.completeSessionUnlessLoaded(sessionId) is SwonalRepository.RemoteFinish.Completed)
        repo.afterRemoteFinishHoldForTest = null
        reader.join()
        assertEquals(emptySet<String>(), midRetry, "a pull treats the completed workout as in progress")
        assertTrue(engine.inProgressSessionIds().isEmpty())
    }

    @Test
    fun `a pull once one of two overlapping remote finishes saved the workout takes a newer deletion`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        val engine = repo.localEngine
        // Two finishes of the workout overlap (a phone retrying): the second finds it taken by the first
        // and carries on that take, so it holds the workout too. Each waits here, after its take and
        // before its completion write, until let go.
        val calls = AtomicInteger()
        val firstWaiting = CompletableDeferred<Unit>()
        val firstGo = CompletableDeferred<Unit>()
        val secondWaiting = CompletableDeferred<Unit>()
        val secondGo = CompletableDeferred<Unit>()
        repo.afterRemoteFinishCommitForTest = {
            if (calls.incrementAndGet() == 1) {
                firstWaiting.complete(Unit); firstGo.await()
            } else {
                secondWaiting.complete(Unit); secondGo.await()
            }
        }
        coroutineScope {
            val first = async { repo.completeSessionUnlessLoaded(sessionId) }
            withTimeout(5_000) { firstWaiting.await() }
            val second = async { repo.completeSessionUnlessLoaded(sessionId) }
            withTimeout(5_000) { secondWaiting.await() }
            // The first one saves the workout; the second has not written yet.
            firstGo.complete(Unit)
            assertTrue(withTimeout(5_000) { first.await() } is SwonalRepository.RemoteFinish.Completed)
            assertTrue(engine.listSessions(alexId).first { it.id == sessionId }.completedAt != null)
            // Another device deletes the completed workout, and this kiosk pulls that before the second
            // finish ends. Complete here, the workout is in progress for no finish: the newer deletion
            // applies, rather than this kiosk's older copy being kept, re-stamped and pushed back.
            val record = repo.localDb.collectSyncPushRequest().sessions.first { it.id == sessionId }
            val del = maxOf(System.currentTimeMillis(), record.updatedAtMs) + 10_000
            repo.localDb.applyPulledSync(
                SyncPullResponse(serverTimeMs = 1, sessions = listOf(record.copy(deletedAtMs = del, revisionMs = del)))
            ) { engine.inProgressSessionIds() }
            assertFalse(
                engine.listSessions(alexId).any { it.id == sessionId },
                "a pull treats the completed workout as in progress while the second finish holds it"
            )
            secondGo.complete(Unit)
            withTimeout(5_000) { second.await() }
        }
        repo.afterRemoteFinishCommitForTest = null
        assertEquals(null, engine.getSessionState().activeSessionId)
        assertTrue(engine.inProgressSessionIds().isEmpty())
    }

    @Test
    fun `a kiosk finish never brings back a workout a remote finish completed and a pull then deleted`() = withRepo { repo ->
        val (alexId, sessionId) = startRoutine(repo, sets = 3)
        val engine = repo.localEngine
        val finished = CompletableDeferred<Unit>()
        var remote: SwonalRepository.RemoteFinish? = null
        var deletionTaken: Boolean? = null
        repo.afterFinishWorkoutForTest = { finished.complete(Unit) }
        // The kiosk's Finish has taken the workout and not yet completed it: a phone finishes the same
        // workout, then another device's newer deletion of it is pulled. Complete now, it is in progress
        // for no finish, so the deletion is taken.
        repo.beforeFinishCompletionForTest = {
            repo.beforeFinishCompletionForTest = null
            remote = repo.completeSessionUnlessLoaded(sessionId)
            val record = repo.localDb.collectSyncPushRequest().sessions.first { it.id == sessionId }
            val del = maxOf(System.currentTimeMillis(), record.updatedAtMs) + 10_000
            repo.localDb.applyPulledSync(
                SyncPullResponse(serverTimeMs = 1, sessions = listOf(record.copy(deletedAtMs = del, revisionMs = del)))
            ) { engine.inProgressSessionIds() }
            deletionTaken = engine.listSessions(alexId).none { it.id == sessionId }
        }
        repo.finishWorkout()
        withTimeout(5_000) { finished.await() }
        repo.afterFinishWorkoutForTest = null
        assertTrue(remote is SwonalRepository.RemoteFinish.Completed)
        assertEquals(true, deletionTaken)
        // The kiosk's Finish completing it after must leave it deleted, not bring it back newer and
        // dirty to push over that deletion.
        assertFalse(engine.listSessions(alexId).any { it.id == sessionId }, "the kiosk's finish brought back the deleted workout")
        assertTrue(repo.localDb.collectSyncPushRequest().sessions.none { it.id == sessionId && it.deletedAtMs == null })
    }

    private companion object {
        const val WEIGHT_OFF_FRAME = """{"type":"telemetry","weight_enabled":false,"rep_count":0}"""
    }

    @Test
    fun `a one-side move in a routine runs each set as Side 1 then Side 2, each logged as its own set`() = withRepo { repo ->
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val pallof = ui.exercises.first { it.name == "Pallof Press" }
        assertEquals("one-side", pallof.sides)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "", userId = alexId, name = "Core",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET", restSeconds = 60,
                        // No perSide: a one-side move follows its catalog sides.
                        items = listOf(WorkoutBlockItem(exerciseId = pallof.id, sets = 2, targetReps = 10, targetWeightLb = 20.0))
                    )
                )
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null || repo.uiStateFlow.value.routineSteps.isEmpty()) delay(20)
        }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        assertEquals(listOf(1 to 1, 1 to 2, 2 to 1, 2 to 2), repo.uiStateFlow.value.routineSteps.map { it.setNumber to it.side })
        for (expectedIdx in 1..3) {
            repo.logCompletedSet(10)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != expectedIdx) delay(20) }
        }
        val sets = repo.localEngine.listSessions(alexId).first { it.id == sessionId }.setLogs.sortedBy { it.stepIndex }
        assertEquals(listOf(Triple(1, 1, 0), Triple(1, 2, 1), Triple(2, 1, 2)), sets.map { Triple(it.setNumber, it.side, it.stepIndex) })
        // Free Lift's tag isn't shown in a routine.
        assertNull(repo.uiStateFlow.value.freeLiftSideShown)
    }

    @Test
    fun `after an app restart, a motor software that stays silent holds the switch to Side 2`() = withRepo { repo ->
        // It took the motor over on boot, and may have hung with the weight on.
        repo.prefs.recordBootMotorOutcome(MotorBootOutcome.TAKEN_OVER, DaemonPresence.INSTALLED)
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val pallof = ui.exercises.first { it.name == "Pallof Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "", userId = alexId, name = "Core",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(pallof.id, sets = 1, targetReps = 10))))
            )
        )
        withTimeout(5_000) { while (repo.uiStateFlow.value.routineSteps.isEmpty()) delay(20) }
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.setsLoggedFlow.value == 0L) delay(20) }
        delay(300)
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
    }

    @Test
    fun `a Free Lift save that ends late leaves the side picked for the next move`() = withRepo { repo ->
        val ui = repo.uiStateFlow.value
        val pallof = ui.exercises.first { it.name == "Pallof Press" }
        val chop = ui.exercises.first { it.name == "Wood Chop" }
        repo.selectFreeExercise(pallof)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.id != pallof.id) delay(20) }
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            repo.selectFreeExercise(chop)
            repo.toggleFreeLiftSide()
        }
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.setsLoggedFlow.value == 0L) delay(20) }
        delay(200)
        assertEquals(chop.id, repo.uiStateFlow.value.activeExercise?.id)
        assertEquals(2, repo.uiStateFlow.value.freeLiftSideShown)
    }

    @Test
    fun `the Free Lift side tag starts over after a routine`() = withRepo { repo ->
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val pallof = ui.exercises.first { it.name == "Pallof Press" }
        repo.selectFreeExercise(pallof)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.id != pallof.id) delay(20) }
        repo.toggleFreeLiftSide()
        assertEquals(2, repo.uiStateFlow.value.freeLiftSideShown)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "", userId = alexId, name = "Core",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(pallof.id, sets = 1, targetReps = 10))))
            )
        )
        withTimeout(5_000) { while (repo.uiStateFlow.value.routineSteps.isEmpty()) delay(20) }
        repo.selectFreeExercise(pallof)
        withTimeout(5_000) { while (repo.uiStateFlow.value.routineSteps.isNotEmpty()) delay(20) }
        assertEquals(1, repo.uiStateFlow.value.freeLiftSideShown)
    }

    @Test
    fun `a Free Lift set of a one-side move logs the side tag, which then flips and can be tapped back`() = withRepo { repo ->
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val pallof = ui.exercises.first { it.name == "Pallof Press" }
        val bench = ui.exercises.first { it.name == "Bench Press" }
        repo.selectFreeExercise(pallof)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.id != pallof.id) delay(20) }
        assertEquals(1, repo.uiStateFlow.value.freeLiftSideShown)

        suspend fun logAndWait(count: Int) {
            repo.logCompletedSet(10)
            withTimeout(5_000) {
                while (repo.localEngine.listSessions(alexId).sumOf { it.setLogs.size } < count) delay(20)
            }
        }
        logAndWait(1)
        withTimeout(5_000) { while (repo.uiStateFlow.value.freeLiftSideShown != 2) delay(20) }
        // Tapped twice: back on Side 2.
        repo.toggleFreeLiftSide()
        assertEquals(1, repo.uiStateFlow.value.freeLiftSideShown)
        repo.toggleFreeLiftSide()
        assertEquals(2, repo.uiStateFlow.value.freeLiftSideShown)
        logAndWait(2)
        withTimeout(5_000) { while (repo.uiStateFlow.value.freeLiftSideShown != 1) delay(20) }

        // A together move has no tag and logs no side; back on the Pallof it starts at Side 1.
        repo.toggleFreeLiftSide()
        assertEquals(2, repo.uiStateFlow.value.freeLiftSideShown)
        repo.selectFreeExercise(bench)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.id != bench.id) delay(20) }
        assertNull(repo.uiStateFlow.value.freeLiftSideShown)
        repo.toggleFreeLiftSide()
        assertNull(repo.uiStateFlow.value.freeLiftSideShown)
        logAndWait(3)
        repo.selectFreeExercise(pallof)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.id != pallof.id) delay(20) }
        assertEquals(1, repo.uiStateFlow.value.freeLiftSideShown)
        // Another lifter's next set starts at Side 1, whatever side this one is on.
        repo.toggleFreeLiftSide()
        val shown = repo.uiStateFlow.value
        assertEquals(2, shown.freeLiftSideShown)
        assertEquals(1, shown.copy(freeLiftSide = shown.freeLiftSide.copy(userId = "someone-else")).freeLiftSideShown)

        val sets = repo.localEngine.listSessions(alexId).flatMap { it.setLogs }.sortedBy { it.timestamp }
        assertEquals(listOf(pallof.id to 1, pallof.id to 2, bench.id to null), sets.map { it.exerciseId to it.side })
        // Free Lift sets have no routine plan apart from the side.
        assertTrue(sets.all { it.stepIndex == null && it.targetReps == null })
    }
}
