package com.swonal.kiosk.sync

import com.swonal.kiosk.net.useLegacyWeightRangeForTest
import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.db.SyncPushRequest
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.ProgramChange
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.createProgram
import com.swonal.kiosk.db.deleteProgram
import com.swonal.kiosk.db.listPrograms
import com.swonal.kiosk.db.StoredExerciseSyncRecord
import com.swonal.kiosk.db.StoredPrSyncRecord
import com.swonal.kiosk.db.StoredSessionSyncRecord
import com.swonal.kiosk.db.StoredSetLogSyncRecord
import com.swonal.kiosk.db.StoredUserSyncRecord
import com.swonal.kiosk.db.StoredTemplateSyncRecord
import com.swonal.kiosk.db.exportRestoreBundle
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.SyncPushResponse
import com.swonal.kiosk.db.ProgramActivationDependency
import com.swonal.kiosk.db.ProgramRun
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.countDirtySyncRows
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.SetTarget
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SyncMode
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class CloudSyncManagerTest {

    private class MemoryPrefs : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(k: String?, d: String?): String? = map[k] as? String ?: d
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
        override fun getInt(k: String?, d: Int): Int = map[k] as? Int ?: d
        override fun getLong(k: String?, d: Long): Long = map[k] as? Long ?: d
        override fun getFloat(k: String?, d: Float): Float = map[k] as? Float ?: d
        override fun getBoolean(k: String?, d: Boolean): Boolean = map[k] as? Boolean ?: d
        override fun contains(k: String?): Boolean = map.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) pending[k] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }

    @Test
    fun programSwitchWaitsForReplacementAcrossBatchesAndRetries() = runBlocking {
        val active = TrainingProgram("first", "Next", listOf(listOf("missing")), id = "new", run = ProgramRun("new", 2))
        val closure = active.copy(id = "old", weeks = listOf(listOf("ok")), run =
            ProgramRun("old", 2, status = "paused", activationDependency = ProgramActivationDependency(active.id, 2)))
        val other = closure.copy(id = "other", run = ProgramRun("other", 1, status = "paused"))
        val earlier = closure.copy(id = "earlier", run = ProgramRun("earlier", 1, status = "paused",
            activationDependency = ProgramActivationDependency(closure.id, 1)))
        val rows = listOf(earlier, closure, other, active)
        assertEquals(rows, rows.readyPrograms { true })
        assertEquals(listOf(other), rows.readyPrograms { it.id != active.id })
        for (response in listOf(SyncPushResponse(), SyncPushResponse(rejectedPrograms = listOf(active.id)))) {
            assertEquals(listOf(other), rows.activateBeforeClosing(4096) {
                assertEquals(listOf(active), it)
                response
            })
        }
        assertEquals(listOf(earlier, closure, other), rows.activateBeforeClosing(4096) {
            assertEquals(listOf(active), it)
            SyncPushResponse(acceptedCounts = mapOf("programs" to 1))
        })
    }

    @Test
    fun serverChangesBeforeSendAndBeforeAcknowledgementKeepTheUploadPending() = runBlocking {
        val dir = Files.createTempDirectory("sync-origin-").toFile()
        val memory = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memory
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx)
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pushed = java.util.concurrent.atomic.AtomicInteger()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/media/program-demo.mp4") {
                    return newFixedLengthResponse(listOf("authorization", "cookie", "range").joinToString("|") { session.headers[it].orEmpty() })
                }
                if (session.uri == "/api/sync/push") {
                    session.parseBody(HashMap())
                    pushed.incrementAndGet()
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                    """{"ok":true,"serverTimeMs":123,"programTargetsSync":true}""")
            }
        }
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val original = "http://127.0.0.1:${server.listeningPort}"
        fun select(url: String, key: String) {
            prefs.clearCredentials()
            prefs.syncServerUrl = url
            memory.edit().putString("api_token", key).putString("session_cookie", "sid=$key").apply()
        }
        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            select(original, "paired")
            val media = CloudSyncManager(db, LocalWorkoutEngine(db), prefs, scope)
            val url = "$original/media/program-demo.mp4"
            assertNull(media.catalogClipCalls("file:///media/program-demo.mp4"))
            assertNull(media.catalogClipCalls("$original/media/ordinary.mp4"))
            assertNull(media.catalogClipCalls("http://127.0.0.1:1/media/program-demo.mp4"))
            val calls = requireNotNull(media.catalogClipCalls(url))
            val request = okhttp3.Request.Builder().url(url).header("Range", "bytes=3-").build()
            calls.newCall(request).execute().use {
                assertEquals("Bearer paired|sid=paired|bytes=3-", it.body?.string())
            }
            val initialEpoch = media.lifecycleEpoch
            media.stop()
            assertTrue(media.lifecycleEpoch != initialEpoch)
            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException::class.java) {
                calls.newCall(request).execute().close()
            }
            val refreshed = requireNotNull(media.catalogClipCalls(url))
            refreshed.newCall(request).execute().use { assertEquals(200, it.code) }
            select(original, "changed")
            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException::class.java) {
                refreshed.newCall(request).execute().close()
            }
            for (host in listOf("http://example.org", "http://10.0.0.1.example.org")) {
                select(host, "secret")
                assertNull(media.catalogClipCalls("$host/media/program-demo.mp4"))
                assertTrue(media.syncNow().exceptionOrNull()?.message.orEmpty().contains("HTTPS"))
            }
            for (host in listOf("https://example.org", "http://192.168.1.10", "http://trainer.local")) {
                select(host, "paired")
                requireNotNull(media.catalogClipCalls("$host/media/program-demo.mp4"))
            }
            media.stop()
            db.createUser("Pending")
            for (phase in listOf("before", "after", "retry")) {
                select(original, "first")
                val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                    val req = chain.request()
                    if (req.url.encodedPath != "/api/sync/push") return@addInterceptor chain.proceed(req)
                    assertEquals("Bearer first", req.header("Authorization"))
                    assertEquals("sid=first", req.header("Cookie"))
                    if (phase == "before") select("http://127.0.0.1:1", "second")
                    val response = chain.proceed(req)
                    if (phase == "after") select("http://127.0.0.1:1", "second")
                    response
                }.build()
                val manager = CloudSyncManager(db, LocalWorkoutEngine(db), prefs, scope, httpClientOverride = client)
                val result = manager.syncNow()
                assertEquals(phase == "retry", result.isSuccess, result.exceptionOrNull()?.message)
                assertEquals(phase != "retry", db.countDirtySyncRows() > 0)
                if (phase == "before") assertEquals(0, pushed.get())
                if (phase == "after") assertEquals(1, pushed.get())
                manager.stop()
            }
        } finally {
            scope.cancel()
            server.stop()
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun encodedBatchesIncludeSeparatorsAndDoNotSplitRows() {
        val rows = listOf("éé", "a", "bb")
        org.junit.jupiter.api.Assertions.assertEquals(listOf(listOf("éé", "a"), listOf("bb")),
            rows.batches(6) { it.toByteArray().size }.toList())
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException::class.java) {
            rows.batches(3) { it.toByteArray().size }.toList()
        }
    }

    @Test
    fun `offline dirty workout pushes cleanly, clears dirty count, and receives MCP queued workout`() {
        val dir = Files.createTempDirectory("swonal-sync-mgr-test-").toFile()
        val memPrefs = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memPrefs
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val acked = AtomicBoolean(false)
        val pushedSeen = AtomicBoolean(false)
        val ackQueuedAtSeen = AtomicBoolean(false)
        val mockServer = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                return when (session.uri) {
                    "/api/sync/push" -> {
                        val files = HashMap<String, String>()
                        runCatching { session.parseBody(files) }
                        val body = files["postData"].orEmpty()
                        if (body.contains("ex-1") && body.contains("145.0")) {
                            pushedSeen.set(true)
                        }
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "application/json",
                            """{"ok":true,"serverTimeMs":2000000,"exerciseIdRemap":{},"acceptedCounts":{"sessions":1,"setLogs":1}}"""
                        )
                    }
                    "/api/sync/pull" -> {
                        val queuedJson = if (pushedSeen.get() && !acked.get()) {
                            """, "pendingQueuedWorkout": { "userId": "u-1", "templateId": "tpl-mcp-1", "templateName": "AI Hypertrophy Push", "blocks": [], "queuedAt": "2026-11-24T09:00:00Z" }"""
                        } else {
                            ""
                        }
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "application/json",
                            """{"serverTimeMs":2000500,"users":[],"exercises":[],"templates":[],"sessions":[],"setLogs":[],"personalRecords":[],"friends":[]$queuedJson}"""
                        )
                    }
                    "/api/sync/ack-queued-workout" -> {
                        val files = HashMap<String, String>()
                        runCatching { session.parseBody(files) }
                        if (files["postData"].orEmpty().contains("2026-11-24T09:00:00Z")) {
                            ackQueuedAtSeen.set(true)
                        }
                        acked.set(true)
                        newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
                    }
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
                }
            }
        }
        mockServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)

        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = "http://127.0.0.1:${mockServer.listeningPort}"

            val db = SwonalDatabase(":memory:", PlaintextTestCipher)
            val engine = LocalWorkoutEngine(db)
            var deliveredQueue: QueuedWorkoutPayload? = null

            val syncManager = CloudSyncManager(
                db = db,
                engine = engine,
                prefs = prefs,
                scope = scope,
                onWorkoutQueued = { q -> deliveredQueue = q }
            )

            runBlocking {
                db.seedIfEmpty(
                    """
                    {
                      "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" } ],
                      "exercises": [ { "id": "ex-1", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" } ]
                    }
                    """.trimIndent(),
                    includeDemoUsersAndRoutines = true
                )
                val sess = engine.createSession("u-1")
                engine.logSet(sess.id, "u-1", "ex-1", 1, "STANDARD", 0, 145.0, 8)
                engine.completeSession(sess.id)
                assertTrue(db.countDirtySyncRows() > 0)

                val res = syncManager.syncNow()
                assertTrue(res.isSuccess)
                assertTrue(pushedSeen.get())
                assertEquals(0, db.countDirtySyncRows())
                assertNotNull(deliveredQueue)
                assertEquals("AI Hypertrophy Push", deliveredQueue?.templateName)
                assertTrue(acked.get())
                assertTrue(ackQueuedAtSeen.get())
            }
            syncManager.stop()
        } finally {
            scope.cancel()
            mockServer.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `first cloud sync pushes local profiles before pulling so real users are never overwritten`() {
        val dir = Files.createTempDirectory("swonal-sync-first-push").toFile()
        val memPrefs = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memPrefs
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val callOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
        val pushedBody = java.util.concurrent.atomic.AtomicReference("")
        val batches = java.util.Collections.synchronizedList(mutableListOf<String>())
        val refused = java.util.concurrent.atomic.AtomicReference("")
        val capable = AtomicBoolean(false)
        val clocks = AtomicBoolean(false)
        val clockEpoch = java.util.concurrent.atomic.AtomicReference("first")
        val failTemplate = AtomicBoolean(false)
        val programHeader = java.util.concurrent.atomic.AtomicReference("")
        val pulledCursor = java.util.concurrent.atomic.AtomicReference("")
        val restoreSupportsPrograms = AtomicBoolean(false)
        val beforePull = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val remoteTemplate = java.util.concurrent.atomic.AtomicReference<StoredTemplateSyncRecord?>(null)

        val mockServer = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                return when (session.uri) {
                    "/api/health" -> newFixedLengthResponse(
                        Response.Status.OK,
                        "application/json",
                        """{"status":"ok","syncProtocolVersion":${CloudSyncManager.SYNC_PROTOCOL_VERSION},"programTargetsSync":${capable.get()}}"""
                    )
                    "/api/sync/push" -> {
                        callOrder.add("push")
                        programHeader.set(session.headers["x-swonal-program-targets"].orEmpty())
                        val files = HashMap<String, String>()
                        runCatching { session.parseBody(files) }
                        pushedBody.set(files["postData"].orEmpty())
                        batches.add(pushedBody.get())
                        if (failTemplate.get() && pushedBody.get().contains("After rollback")) {
                            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "retry")
                        }
                        val rejected = refused.get().takeIf { it.isNotEmpty() && pushedBody.get().contains(it) && pushedBody.get().contains("setTargets") }
                            ?.let { """[{"id":"$it","unknownExerciseIds":[]}]""" } ?: "[]"
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "application/json",
                            """{"ok":true,"programClocksSync":${clocks.get()},"programClocksEpoch":"${clockEpoch.get()}","rejectedTemplates":$rejected,"serverTimeMs":3000000,"exerciseIdRemap":{},"acceptedCounts":{"users":1}}"""
                        )
                    }
                    "/api/sync/pull" -> {
                        callOrder.add("pull")
                        pulledCursor.set(session.parms["since"].orEmpty())
                        beforePull.getAndSet(null)?.invoke()
                        val update = remoteTemplate.get()
                        if (update != null) return newFixedLengthResponse(Response.Status.OK, "application/json",
                            SwonalJson.encodeToString(SyncPullResponse.serializer(), SyncPullResponse(serverTimeMs = 3000500, templates = listOf(update))))
                        // Even if a legacy server returns an untouched dummy user, it must be ignored
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "application/json",
                            """{"serverTimeMs":3000500,"users":[{"id":"11111111-1111-4111-8111-111111111111","name":"Alex","avatarColor":"#3B82F6","preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#00F0FF","weightUnit":"LB","createdAt":"1970-01-01T00:00:00Z","updatedAt":"1970-01-01T00:00:00Z","updatedAtMs":0}],"exercises":[],"templates":[],"sessions":[],"setLogs":[],"personalRecords":[],"friends":[]}"""
                        )
                    }
                    "/api/sync/restore-bundle" -> {
                        val programFields = if (restoreSupportsPrograms.get()) ",\"programs\":[],\"programShelves\":[]" else ""
                        newFixedLengthResponse(Response.Status.OK, "application/json",
                            "{\"version\":1,\"users\":[],\"exercises\":[],\"templates\":[],\"sessions\":[],\"setLogs\":[],\"personalRecords\":[],\"friends\":[]$programFields}")
                    }
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
                }
            }
        }
        mockServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)

        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = "http://127.0.0.1:${mockServer.listeningPort}"
            val db = SwonalDatabase(":memory:", PlaintextTestCipher)
            val engine = LocalWorkoutEngine(db)
            val syncManager = CloudSyncManager(db = db, engine = engine, prefs = prefs, scope = scope)

            runBlocking {
                val user = engine.createUser("Rob", "#FF007A", "LB")
                val exercise = db.createExercise("Press", "Chest")
                val native = db.createTemplate(user.id, "Native program", null, listOf(WorkoutBlock(items = listOf(
                    WorkoutBlockItem(exercise.id, sets = 2, setTargets = listOf(SetTarget(reps = 12), SetTarget(reps = 10)))
                ))))
                val session = db.createSession(user.id, native.id)
                db.insertSetAndEvaluatePr(session.id, user.id, exercise.id, 1, "standard", 0, 20.0, 8, 160.0, null, 25.0)
                val res = syncManager.syncNow()
                assertTrue(res.isSuccess) { "Expected syncNow() to succeed, got: ${res.exceptionOrNull()}" }
                assertEquals(listOf("push", "pull"), callOrder)
                assertTrue(pushedBody.get().contains("\"Rob\""), "Expected local profile Rob in initial push")
                val users = db.listUsers()
                assertEquals(listOf("Rob"), users.map { it.name })
                assertTrue(!pushedBody.get().contains(native.id), "Legacy server must not receive native set targets")
                assertEquals("1", programHeader.get())
                assertTrue(pushedBody.get().contains(session.id), "Legacy history still syncs")
                assertEquals(native.id, db.getSessionWithLogs(session.id)?.templateId)
                capable.set(true)
                refused.set(native.id)
                repeat(2) {
                    batches.clear()
                    assertTrue(syncManager.syncNow().isSuccess)
                    if (it == 0) assertEquals("0", pulledCursor.get())
                    assertTrue(batches.any { body -> body.contains(native.id) && body.contains("setTargets") })
                    val history = batches.filter { body -> body.contains(session.id) }
                    if (it == 0) {
                        assertTrue(history.single().contains(native.id), "Keep the link if the server has an older revision")
                        assertTrue(!history.single().contains("setTargets"), "Send history separately from rejected changes")
                        assertEquals(native.id, db.getSessionWithLogs(session.id)?.templateId)
                    } else assertTrue(history.isEmpty(), "Do not send the same history again on rejection")
                }
                refused.set("")
                batches.clear()
                assertTrue(syncManager.syncNow().isSuccess)
                val parent = batches.indexOfFirst { it.contains(native.id) && it.contains("setTargets") }
                val child = batches.indexOfFirst { it.contains(session.id) && it.contains(native.id) }
                assertTrue(parent >= 0 && child > parent, "Recovered server receives the native link after its prescription")
                // Simulate a rolled-back server. The clean owner must be recreated
                // before a new linked routine reaches the template-only request.
                val linked = db.createTemplate(user.id, "After rollback", null, listOf(WorkoutBlock(items = listOf(
                    WorkoutBlockItem(exercise.id, sets = 1)
                ))))
                val linkedSession = db.createSession(user.id, linked.id)
                db.insertSetAndEvaluatePr(linkedSession.id, user.id, exercise.id, 1, "standard", 0, 20.0, 8, 160.0, null, 25.0)
                // A legacy profile acknowledgement must invalidate edit support even if the template fails.
                db.setSetting("history_edit_sync_server", "1")
                failTemplate.set(true)
                assertTrue(syncManager.syncNow().isFailure)
                assertEquals(null, db.getSetting("history_edit_sync_server"))
                failTemplate.set(false)
                batches.clear()
                assertTrue(syncManager.syncNow().isSuccess)
                val profileBatch = batches.indexOfFirst { it.contains("lifterProfiles") && it.contains("Rob") }
                val templateBatch = batches.indexOfFirst { it.contains("After rollback") }
                assertTrue(profileBatch >= 0 && templateBatch > profileBatch)
                assertTrue(batches.indexOfFirst { it.contains(linkedSession.id) } > templateBatch)
                // Same URL and unchanged program-target support. A new server must receive
                // previously acknowledged standalone snapshots once, including after rollback.
                repeat(3) { cycle ->
                    // A restored database can keep clock support and the URL but lose attribution.
                    if (cycle == 2) clockEpoch.set("restored")
                    clocks.set(true)
                    repeat(2) { attempt ->
                        batches.clear()
                        assertTrue(syncManager.syncNow().isSuccess)
                        val sent = batches.filter { it.contains(linkedSession.id) }
                        assertEquals(if (attempt == 0) 1 else 0, sent.size)
                        if (attempt == 0) {
                            val replay = SwonalJson.decodeFromString(com.swonal.kiosk.db.SyncPushRequest.serializer(), sent.single())
                            val requests = batches.map {
                                SwonalJson.decodeFromString(com.swonal.kiosk.db.SyncPushRequest.serializer(), it)
                            }
                            assertTrue(requests.any { batch -> batch.lifterProfiles.any { it.id == user.id } })
                            assertTrue(requests.any { batch -> batch.exercises.any { it.id == exercise.id } })
                            assertTrue(requests.any { batch -> batch.templates.any { it.id == linked.id } })
                            assertTrue(replay.setLogs.any { it.sessionId == linkedSession.id })
                            assertEquals(emptyMap<String, Long>(), replay.sessions.single { it.id == linkedSession.id }.programClocks)
                        }
                    }
                    if (cycle == 0) {
                        clocks.set(false)
                        assertTrue(syncManager.syncNow().isSuccess)
                    }
                }
                capable.set(false)
                assertTrue(syncManager.syncNow().isSuccess)
                assertEquals(null, db.getSetting("program_targets_sync_base"))
                assertEquals("3000500", pulledCursor.get())
                capable.set(true)
                val wire = db.exportRestoreBundle().templates.single { it.id == native.id }
                remoteTemplate.set(wire.copy(name = "Updated during full pull", updatedAtMs = wire.updatedAtMs + 1))
                beforePull.set { syncManager.stop() } // Reconfiguration while the HTTP pull is pending.
                assertTrue(syncManager.syncNow().isSuccess)
                assertEquals("0", pulledCursor.get())
                assertEquals("Updated during full pull", db.getTemplateById(native.id)?.name)
                assertEquals(prefs.syncServerUrl, db.getSetting("program_targets_sync_base"))
                remoteTemplate.set(null)
                assertEquals(false, syncManager.restoreFromServer().getOrThrow().includesProgramState)
                restoreSupportsPrograms.set(true)
                assertEquals(true, syncManager.restoreFromServer().getOrThrow().includesProgramState)
            }
            syncManager.stop()
        } finally {
            scope.cancel()
            mockServer.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reconfiguring during a socket handshake permits the replacement socket to forward events`() {
        val dir = Files.createTempDirectory("swonal-sync-socket").toFile()
        val memPrefs = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memPrefs
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val oldHandshake = java.util.concurrent.CountDownLatch(1)
        val releaseOld = java.util.concurrent.CountDownLatch(1)
        val received = java.util.concurrent.CountDownLatch(1)
        val old = okhttp3.mockwebserver.MockWebServer()
        val replacement = okhttp3.mockwebserver.MockWebServer()
        fun dispatcher(delayOld: Boolean) = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (request.path == "/ws/sync") {
                    if (delayOld) {
                        oldHandshake.countDown()
                        releaseOld.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
                        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                            if (!delayOld && text.contains("replacement-probe")) received.countDown()
                        }
                    })
                }
                return okhttp3.mockwebserver.MockResponse().setBody("""{"ok":true,"serverTimeMs":123,"programTargetsSync":true}""")
            }
        }
        old.dispatcher = dispatcher(true)
        replacement.dispatcher = dispatcher(false)
        old.start(java.net.InetAddress.getLoopbackAddress(), 0)
        replacement.start(java.net.InetAddress.getLoopbackAddress(), 0)
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val manager = CloudSyncManager(db, LocalWorkoutEngine(db), prefs, scope)
        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = old.url("/").toString()
            manager.startOrReconfigure()
            assertTrue(oldHandshake.await(10, java.util.concurrent.TimeUnit.SECONDS))
            prefs.syncServerUrl = replacement.url("/").toString()
            manager.startOrReconfigure()
            releaseOld.countDown()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
            while (received.count > 0 && System.nanoTime() < deadline) {
                manager.forwardSessionEvent("replacement-probe", kotlinx.serialization.json.JsonObject(emptyMap()))
                received.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            assertEquals(0L, received.count)
        } finally {
            releaseOld.countDown()
            manager.stop()
            scope.cancel()
            old.shutdown()
            replacement.shutdown()
            dir.deleteRecursively()
        }
    }

    /** A server that ignores deletions and keeps sending the program, then one that stores them. */
    @Test
    fun `a program deletion stays queued until a server confirms it`() {
        val dir = Files.createTempDirectory("swonal-sync-program-delete").toFile()
        val memPrefs = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memPrefs
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storesDeletions = AtomicBoolean(false)
        val conflict = AtomicBoolean(false)
        val receivedDeletions = java.util.concurrent.atomic.AtomicInteger()
        val pushed = java.util.concurrent.atomic.AtomicReference(SyncPushRequest())
        val remote = java.util.concurrent.atomic.AtomicReference<TrainingProgram?>(null)
        val mockServer = object : NanoHTTPD("127.0.0.1", 0) {
            private fun json(body: String) = newFixedLengthResponse(Response.Status.OK, "application/json", body)
            override fun serve(session: IHTTPSession): Response = when (session.uri) {
                "/api/health" -> json("""{"status":"ok","programTargetsSync":true}""")
                "/api/sync/push" -> {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    pushed.set(SwonalJson.decodeFromString(SyncPushRequest.serializer(), files["postData"].orEmpty()))
                    if (conflict.get()) {
                        val id = pushed.get().programs.single().id
                        json("""{"ok":true,"serverTimeMs":3000000,"rejectedPrograms":["$id"],"conflictingPrograms":["$id"]}""")
                    } else {
                        receivedDeletions.addAndGet(pushed.get().programDeletions.size)
                        val stored = if (storesDeletions.get()) ",\"programDeletions\":${pushed.get().programDeletions.size}" else ""
                        json("""{"ok":true,"serverTimeMs":3000000,"acceptedCounts":{"programs":1$stored}}""")
                    }
                }
                "/api/sync/pull" -> json(SwonalJson.encodeToString(SyncPullResponse.serializer(),
                    SyncPullResponse(serverTimeMs = 3000500, programs = if (conflict.get() && session.parms["since"] != "0")
                        emptyList() else listOfNotNull(remote.get()))))
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
            }
        }
        mockServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = "http://127.0.0.1:${mockServer.listeningPort}"
            val db = SwonalDatabase(":memory:", PlaintextTestCipher)
            val syncManager = CloudSyncManager(db = db, engine = LocalWorkoutEngine(db), prefs = prefs, scope = scope)
            fun sync() = runBlocking { syncManager.syncNow().getOrThrow() }
            runBlocking {
                val user = db.createUser("Rob")
                val routine = db.createTemplate(user.id, "Upper", null, emptyList())
                sync()
                val plan = db.createProgram(TrainingProgram(user.id, "Build", listOf(listOf(routine.id))))
                val reply = plan.copy(run = plan.run!!.copy(revision = plan.run!!.revision + 1_000_000, favorite = true))
                conflict.set(true)
                remote.set(reply)
                sync()
                assertTrue(db.listPrograms(user.id).single().run!!.favorite)
                assertTrue(db.collectSyncPushRequest().programs.isEmpty())
                conflict.set(false)
                remote.set(null)
                db.deleteProgram(ProgramChange(user.id, plan.id, "delete"))
                // Ignored, with nothing sent back: only the missing count keeps it queued.
                repeat(2) {
                    sync()
                    assertEquals(listOf(plan.id), pushed.get().programDeletions.map { it.id })
                }
                assertEquals(1, db.collectSyncPushRequest().programDeletions.size)
                remote.set(reply)
                repeat(2) {
                    sync()
                    assertEquals(listOf(plan.id), pushed.get().programDeletions.map { it.id })
                    assertTrue(db.listPrograms(user.id).isEmpty())
                }
                storesDeletions.set(true)
                remote.set(null)
                sync()
                assertEquals(listOf(plan.id), pushed.get().programDeletions.map { it.id })
                sync()
                assertTrue(pushed.get().programDeletions.isEmpty())

                // A large deletion history must also travel through the split-upload path.
                val deletionCount = 20_000
                db.withTx { connection ->
                    connection.prepare("""
                        WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < ?)
                        INSERT INTO program_deletions(id, user_id, deleted_at_ms, dirty_sync)
                        SELECT printf('00000000-0000-4000-8000-%012d', n), ?, 1, 1 FROM ids
                    """.trimIndent()).useStmt { statement ->
                        statement.bindInt(1, deletionCount)
                        statement.bindText(2, user.id)
                        statement.step()
                    }
                }
                storesDeletions.set(false)
                receivedDeletions.set(0)
                sync()
                assertEquals(deletionCount, receivedDeletions.get())
                assertEquals(deletionCount, db.collectSyncPushRequest().programDeletions.size)
                storesDeletions.set(true)
                receivedDeletions.set(0)
                sync()
                assertEquals(deletionCount, receivedDeletions.get())
                assertTrue(db.collectSyncPushRequest().programDeletions.isEmpty())
            }
            syncManager.stop()
        } finally {
            scope.cancel()
            mockServer.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pull backfills legacy clocks once including standalone snapshots`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        try {
            val user = db.createUser("Lifter")
            val other = db.createUser("Partner")
            val legacy = StoredSessionSyncRecord("legacy", user.id, startedAt = "2026-01-01T00:00:00Z")
            val active = mapOf(java.util.UUID.randomUUID().toString() to 123L)
            val sessions = listOf(legacy, legacy.copy(id = "second"))
            db.applyPulledSync(SyncPullResponse(sessions = sessions))
            db.applyPulledSync(SyncPullResponse(sessions = sessions.map { it.copy(userId = other.id, programClocks = active) }))
            assertTrue(db.exportRestoreBundle().sessions.all { it.programClocks == null })
            val updates = listOf(legacy.copy(programClocks = emptyMap()), sessions.last().copy(programClocks = active))
            repeat(2) { db.applyPulledSync(SyncPullResponse(sessions = updates)) }
            db.applyPulledSync(SyncPullResponse(sessions = sessions.map { it.copy(programClocks = mapOf("other" to 1L)) }))
            val saved = db.exportRestoreBundle().sessions.associateBy { it.id }
            assertEquals(emptyMap<String, Long>(), saved.getValue("legacy").programClocks)
            assertEquals(active, saved.getValue("second").programClocks)
        } finally { db.close() }
    }

    @Test
    fun `applyPulledSync merges PR max on exercise remap, handles tombstoned FKs, and missing templateId falls back safely`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        db.seedIfEmpty(
            """
            {
              "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-local", "name": "Incline Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
            """.trimIndent(),
            includeDemoUsersAndRoutines = true
        )
        // Log high PR on local ID + lower PR already on canonical server ID
        val s1 = engine.createSession("u-1")
        engine.logSet(s1.id, "u-1", "ex-local", 1, "STANDARD", 0, 180.0, 5) // 1RM = 210.0

        val now = System.currentTimeMillis()
        db.applyPulledSync(
            SyncPullResponse(
                serverTimeMs = now,
                users = listOf(
                    StoredUserSyncRecord(
                        id = "u-deleted",
                        name = "Former User",
                        avatarColor = "#3B82F6",
                        preferredMusicProvider = "spotify",
                        themeMode = "dark",
                        accentColor = "#00F0FF",
                        weightUnit = "LB",
                        createdAt = "2026-01-01T00:00:00Z",
                        updatedAt = "2026-01-02T00:00:00Z",
                        updatedAtMs = now,
                        deletedAtMs = now
                    )
                ),
                exercises = listOf(
                    StoredExerciseSyncRecord(
                        id = "ex-canonical-srv",
                        name = "Incline Press",
                        muscleGroup = "Chest",
                        accessory = "HANDLES",
                        updatedAtMs = now + 100
                    )
                ),
                personalRecords = listOf(
                    StoredPrSyncRecord(
                        id = "pr-srv",
                        userId = "u-1",
                        exerciseId = "ex-canonical-srv",
                        oneRepMaxEst = 120.0,
                        maxWeightLb = 100.0,
                        updatedAt = "2026-01-02T00:00:00Z",
                        updatedAtMs = now
                    )
                ),
                sessions = listOf(
                    StoredSessionSyncRecord(
                        id = "sess-hist-deleted-user",
                        userId = "u-deleted",
                        templateId = null,
                        startedAt = "2026-01-01T10:00:00Z",
                        completedAt = "2026-01-01T10:30:00Z",
                        totalVolume = 500.0,
                        updatedAtMs = now
                    )
                ),
                setLogs = listOf(
                    StoredSetLogSyncRecord(
                        id = "sl-hist-1",
                        sessionId = "sess-hist-deleted-user",
                        exerciseId = "ex-canonical-srv",
                        setNumber = 1,
                        mode = "standard",
                        weightLb = 50.0,
                        repsCompleted = 10,
                        volumeLb = 500.0,
                        timestamp = "2026-01-01T10:15:00Z",
                        updatedAtMs = now
                    )
                )
            )
        )

        val prs = db.listPrs("u-1")
        val mergedPr = prs.firstOrNull { it.exerciseId == "ex-canonical-srv" }
        assertNotNull(mergedPr)
        assertEquals(180.0, mergedPr?.maxWeightLb)
        assertTrue((mergedPr?.oneRepMaxEst ?: 0.0) >= 210.0)

        // Creating a session with a templateId not yet present locally must not throw FK exception
        val fallbackSession = engine.createSession("u-1", "template-not-yet-synced")
        assertNull(fallbackSession.templateId)
    }

    @Test
    fun `applyPulledSync exercise remap keeps remembered settings, newest row wins`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        db.seedIfEmpty(
            """
            {
              "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" }, { "id": "u-2", "name": "Taylor", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-local", "name": "Incline Press", "muscleGroup": "Chest", "accessory": "HANDLES" },
                { "id": "ex-canonical-srv", "name": "Incline Press (old)", "muscleGroup": "Chest", "accessory": "HANDLES" }
              ]
            }
            """.trimIndent(),
            includeDemoUsersAndRoutines = true
        )
        // Taylor already has an older row on the canonical ID; Alex only has the local ID
        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref("u-2", "ex-canonical-srv", weightLb = 30.0))
        Thread.sleep(5)
        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref("u-1", "ex-local", weightLb = 55.0, mode = "chains", modifierPct = 25, accessory = "BAR"))
        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref("u-2", "ex-local", weightLb = 40.0))

        val now = System.currentTimeMillis()
        db.applyPulledSync(
            SyncPullResponse(
                serverTimeMs = now,
                exercises = listOf(
                    StoredExerciseSyncRecord(id = "ex-canonical-srv", name = "Incline Press", muscleGroup = "Chest", accessory = "HANDLES", updatedAtMs = now + 100)
                )
            )
        )

        val alex = engine.getExercisePref("u-1", "ex-canonical-srv")
        assertNotNull(alex)
        assertEquals(55.0, alex?.weightLb)
        assertEquals("chains", alex?.mode)
        assertEquals("BAR", alex?.accessory)
        assertEquals(40.0, engine.getExercisePref("u-2", "ex-canonical-srv")?.weightLb) // newer local row wins
        assertNull(engine.getExercisePref("u-1", "ex-local"))
    }

    @Test
    fun `initial server import replaces seeded demo users even when server timestamps are older and prunes ghost demo profiles`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        db.seedIfEmpty(
            """
            {
              "users": [
                { "id": "11111111-1111-4111-8111-111111111111", "name": "Alex", "weightUnit": "LB" },
                { "id": "22222222-2222-4222-8222-222222222222", "name": "Taylor", "weightUnit": "LB" },
                { "id": "33333333-3333-4333-8333-333333333333", "name": "GhostDemo", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-1", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "recommendedHeight": 2, "recommendedRotation": 0, "recommendedAngle": 0, "unilateral": false }
              ],
              "personalRecords": [
                { "id": "pr-demo", "userId": "11111111-1111-4111-8111-111111111111", "exerciseId": "ex-1", "oneRepMaxEst": 999.0, "maxWeightLb": 999.0 }
              ]
            }
            """.trimIndent(),
            includeDemoUsersAndRoutines = true
        )

        // Simulate older real server profiles sharing the canonical v1 UUIDs
        val olderServerTs = 1_700_000_000_000L
        db.applyPulledSync(
            SyncPullResponse(
                serverTimeMs = olderServerTs + 1000L,
                users = listOf(
                    StoredUserSyncRecord(
                        id = "11111111-1111-4111-8111-111111111111",
                        name = "Rob",
                        avatarColor = "#FF007A",
                        preferredMusicProvider = "spotify",
                        themeMode = "dark",
                        accentColor = "#FF007A",
                        weightUnit = "LB",
                        createdAt = "2025-01-01T00:00:00Z",
                        updatedAt = "2025-01-02T00:00:00Z",
                        updatedAtMs = olderServerTs
                    ),
                    StoredUserSyncRecord(
                        id = "22222222-2222-4222-8222-222222222222",
                        name = "Jeri",
                        avatarColor = "#00F0FF",
                        preferredMusicProvider = "spotify",
                        themeMode = "dark",
                        accentColor = "#00F0FF",
                        weightUnit = "LB",
                        createdAt = "2025-01-01T00:00:00Z",
                        updatedAt = "2025-01-02T00:00:00Z",
                        updatedAtMs = olderServerTs
                    )
                ),
                personalRecords = listOf(
                    StoredPrSyncRecord(
                        id = "pr-real",
                        userId = "11111111-1111-4111-8111-111111111111",
                        exerciseId = "ex-1",
                        oneRepMaxEst = 145.0,
                        maxWeightLb = 120.0,
                        updatedAt = "2025-01-02T00:00:00Z",
                        updatedAtMs = olderServerTs
                    )
                )
            ),
            preferRemoteOnInitialImport = true
        )

        val users = db.listUsers()
        assertEquals(listOf("Rob", "Jeri"), users.map { it.name })
        assertEquals(0, db.countDirtySyncRows())
        val prs = db.listPrs("11111111-1111-4111-8111-111111111111")
        assertEquals(1, prs.size)
        assertEquals(120.0, prs.first().maxWeightLb)
    }

    @Test
    fun `applyPulledSync skips PRs with no estimated 1RM (0-rep leftovers) and keeps real ones`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        db.seedIfEmpty(
            """
            {
              "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-pr", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "recommendedHeight": 2, "recommendedRotation": 0, "recommendedAngle": 0, "unilateral": false },
                { "id": "ex-fresh", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "recommendedHeight": 2, "recommendedRotation": 0, "recommendedAngle": 0, "unilateral": false },
                { "id": "ex-real", "name": "Goblet Squat", "muscleGroup": "Legs", "accessory": "HANDLES", "recommendedHeight": 2, "recommendedRotation": 0, "recommendedAngle": 0, "unilateral": false }
              ],
              "personalRecords": [
                { "id": "pr-existing", "userId": "u-1", "exerciseId": "ex-pr", "oneRepMaxEst": 85.0, "maxWeightLb": 65.0 }
              ]
            }
            """.trimIndent(),
            includeDemoUsersAndRoutines = true
        )

        val now = System.currentTimeMillis()
        fun pr(id: String, exerciseId: String, oneRm: Double, maxW: Double) = StoredPrSyncRecord(
            id = id, userId = "u-1", exerciseId = exerciseId,
            oneRepMaxEst = oneRm, maxWeightLb = maxW,
            updatedAt = "2026-01-02T00:00:00Z", updatedAtMs = now
        )
        // Same path the cloud pull, cloud restore and local JSON restore all use
        db.applyPulledSync(
            SyncPullResponse(
                serverTimeMs = now,
                personalRecords = listOf(
                    pr("pr-zero-new", "ex-fresh", 0.0, 150.0), // would create a PR from nothing
                    pr("pr-zero-heavy", "ex-pr", 0.0, 200.0), // would raise the real PR's max weight
                    pr("pr-real", "ex-real", 53.3, 40.0)
                )
            )
        )

        val prs = db.listPrs("u-1").associateBy { it.exerciseId }
        assertNull(prs["ex-fresh"])
        assertEquals(65.0, prs["ex-pr"]?.maxWeightLb)
        assertEquals(85.0, prs["ex-pr"]?.oneRepMaxEst)
        assertEquals(53.3, prs["ex-real"]?.oneRepMaxEst)
        assertEquals(40.0, prs["ex-real"]?.maxWeightLb)
    }

    @Test
    fun `warns without breaking sync when remote server advertises newer syncProtocolVersion`() {
        val dir = Files.createTempDirectory("swonal-sync-proto-test-").toFile()
        val memPrefs = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memPrefs
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val warnings = mutableListOf<String>()

        val mockServer = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                return when (session.uri) {
                    "/api/health" -> newFixedLengthResponse(
                        Response.Status.OK,
                        "application/json",
                        """{"status":"ok","syncProtocolVersion":${CloudSyncManager.SYNC_PROTOCOL_VERSION + 1}}"""
                    )
                    "/api/sync/push" -> {
                        val files = HashMap<String, String>()
                        runCatching { session.parseBody(files) }
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "application/json",
                            """{"ok":true,"syncProtocolVersion":${CloudSyncManager.SYNC_PROTOCOL_VERSION + 1},"serverTimeMs":2000000,"exerciseIdRemap":{},"acceptedCounts":{}}"""
                        )
                    }
                    "/api/sync/pull" -> newFixedLengthResponse(
                        Response.Status.OK,
                        "application/json",
                        """{"syncProtocolVersion":${CloudSyncManager.SYNC_PROTOCOL_VERSION + 1},"serverTimeMs":2000500,"users":[],"exercises":[],"templates":[],"sessions":[],"setLogs":[],"personalRecords":[],"friends":[]}"""
                    )
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
                }
            }
        }
        mockServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)

        try {
            prefs.syncMode = SyncMode.SERVER_SYNC
            prefs.syncServerUrl = "http://127.0.0.1:${mockServer.listeningPort}"

            val db = SwonalDatabase(":memory:", PlaintextTestCipher)
            val engine = LocalWorkoutEngine(db)
            val syncManager = CloudSyncManager(
                db = db,
                engine = engine,
                prefs = prefs,
                scope = scope,
                onProtocolWarning = { warnings.add(it) }
            )

            runBlocking {
                val res = syncManager.syncNow()
                assertTrue(res.isSuccess) { "Expected syncNow() to succeed, got: ${res.exceptionOrNull()}" }
            }
            assertEquals(1, warnings.size)
            assertTrue(warnings[0].contains("syncProtocolVersion=${CloudSyncManager.SYNC_PROTOCOL_VERSION + 1}"))

            // Matching or absent version should not warn
            warnings.clear()
            syncManager.checkRemoteProtocolVersion(null)
            syncManager.checkRemoteProtocolVersion(CloudSyncManager.SYNC_PROTOCOL_VERSION)
            assertTrue(warnings.isEmpty())

            syncManager.stop()
        } finally {
            scope.cancel()
            mockServer.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `SwonalRepository startup without seedCatalogJson reconciles catalog exercises without seeding dummy users`() {
        val dir = Files.createTempDirectory("swonal-no-demo-seed-test-").toFile()
        val memPrefs = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memPrefs
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val catalogJson = File("../../catalog/exercises.json").readText()
        val legacyJson = File("../../catalog/legacy-seed.json").readText()
        val coreIds = com.swonal.kiosk.db.ExerciseCatalog.load(catalogJson, legacyJson).entries
            .filterNot { it.key in com.swonal.kiosk.db.ProgramImport.rules.programKeys }
            .map { it.id }.toSet()
        val repo = com.swonal.kiosk.net.SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = com.swonal.kiosk.net.LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = null,
            exerciseCatalogJson = catalogJson,
            exerciseLegacySeedJson = legacyJson,
            secretCipherOverride = PlaintextTestCipher
        )
        repo.useLegacyWeightRangeForTest()
        try {
            runBlocking {
                repo.refreshAppState()
                val ui = repo.uiStateFlow.value
                assertTrue(ui.users.isEmpty(), "Expected no auto-seeded dummy users, got: ${ui.users.map { it.name }}")
                assertTrue(ui.templates.isEmpty(), "Expected no auto-seeded demo templates")
                assertEquals(coreIds, ui.exercises.map { it.id }.toSet())
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
