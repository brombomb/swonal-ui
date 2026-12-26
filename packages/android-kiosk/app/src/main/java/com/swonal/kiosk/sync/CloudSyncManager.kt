package com.swonal.kiosk.sync

import com.swonal.kiosk.db.RestoreBundleDto
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.markAllLocalDataDirtyForInitialPush
import com.swonal.kiosk.db.countDirtySyncRows
import com.swonal.kiosk.db.markPushedClean
import com.swonal.kiosk.db.programTargetTemplateIds
import com.swonal.kiosk.db.markProgramLinkedSessionsDirty
import com.swonal.kiosk.db.history.noteServerHistoryEditSync
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.net.SyncMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ServerRestoreResult(val includesProgramState: Boolean)

/**
 * Optional Power-User Home / Cloud Server synchronization engine.
 * - Strictly background / non-blocking: local Kiosk workouts never stall when offline.
 * - Handles seamless legacy upgrade import, idempotent push, LWW/tombstone pull,
 *   24/7 offline MCP queued-workout retrieval, and live /ws/sync event forwarding.
 */
class CloudSyncManager(
    private val db: SwonalDatabase,
    private val engine: LocalWorkoutEngine,
    private val prefs: SwonalPreferences,
    private val scope: CoroutineScope,
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null,
    private val mediaRootDir: java.io.File? = null,
    private val onStatusUpdate: (connected: Boolean, pendingCount: Int, lastSyncedAtMs: Long?, error: String?) -> Unit = { _, _, _, _ -> },
    private val onDataPulled: suspend () -> Unit = {},
    private val onWorkoutQueued: suspend (QueuedWorkoutPayload) -> Unit = {},
    private val catalogUnlocked: () -> Boolean = { true },
    private val onProtocolWarning: (String) -> Unit = { msg -> runCatching { android.util.Log.w(TAG, msg) } }
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client: OkHttpClient = httpClientOverride ?: OkHttpClient.Builder().apply {
        connectTimeout(5, TimeUnit.SECONDS)
        readTimeout(15, TimeUnit.SECONDS)
        writeTimeout(10, TimeUnit.SECONDS)
        pingInterval(20, TimeUnit.SECONDS)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()

    // Catalog transfers run independently so a large download cannot delay workout or queue sync.
    private val catalogClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false)
            .readTimeout(90, TimeUnit.SECONDS).writeTimeout(90, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES).build()
    }
    @Volatile private var catalogJob: Job? = null
    private val syncMutex = Mutex()
    private val running = AtomicBoolean(false)
    private val lastTelemetrySentMs = AtomicLong(0L)

    @Volatile
    private var syncWs: WebSocket? = null
    @Volatile
    private var wsConnected = false
    @Volatile
    private var lastSyncedAtMs: Long? = null
    @Volatile
    private var periodicJob: Job? = null
    @Volatile
    private var wsLoopJob: Job? = null
    @Volatile
    private var debounceJob: Job? = null
    @Volatile
    private var warnedProtocolVersion: Int? = null

    private fun isEnabled(): Boolean =
        prefs.syncMode == SyncMode.SERVER_SYNC && prefs.syncServerUrl.trim().isNotBlank()

    private fun serverBaseUrl(): String = prefs.syncServerUrl.trim().removeSuffix("/")

    fun startOrReconfigure() {
        stop()
        if (!isEnabled()) {
            scope.launch {
                val dirty = runCatching { db.countDirtySyncRows() }.getOrDefault(0)
                onStatusUpdate(false, dirty, lastSyncedAtMs, null)
            }
            return
        }
        running.set(true)
        periodicJob = scope.launch(Dispatchers.IO) {
            syncNow()
            while (isActive && running.get()) {
                delay(60_000L)
                if (isEnabled()) {
                    syncNow()
                }
            }
        }
        wsLoopJob = scope.launch(Dispatchers.IO) {
            var backoffMs = 2000L
            while (isActive && running.get()) {
                if (!wsConnected && syncWs == null && isEnabled()) {
                    openSyncSocket()
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                } else {
                    backoffMs = 2000L
                }
                delay(backoffMs)
            }
        }
    }

    fun stop() {
        running.set(false)
        catalogJob?.cancel()
        debounceJob?.cancel()
        periodicJob?.cancel()
        wsLoopJob?.cancel()
        debounceJob = null
        periodicJob = null
        wsLoopJob = null
        wsConnected = false
        syncWs?.close(1000, "Sync disabled")
        syncWs = null
        warnedProtocolVersion = null
    }

    fun requestDebouncedSync() {
        if (!isEnabled()) return
        debounceJob?.cancel()
        debounceJob = scope.launch(Dispatchers.IO) {
            delay(1500L)
            syncNow()
        }
    }

    suspend fun syncNow(): Result<Unit> = syncMutex.withLock {
        if (!isEnabled()) {
            return Result.failure(IllegalStateException("Sync mode is Standalone"))
        }
        val base = serverBaseUrl()
        val res = runCatching {
            val programTargets = checkRemoteHealthProtocol(base)

            // First cloud sync: always push local data FIRST so real on-device profiles/history
            // are never lost or overwritten by an empty/newly-seeded server. Subsequent syncs use
            // standard delta push + pull where newer/cloud changes win.
            val isInitialSync = db.getSetting(LocalWorkoutEngine.SETTING_INITIAL_SERVER_IMPORT_DONE).isNullOrBlank()
            if (isInitialSync) {
                db.markAllLocalDataDirtyForInitialPush()
            }

            // 1. Push dirty local rows idempotently. The first push a server answers as edit-aware
            // (PR 14b) marks the history edits and deletions an older server dropped, and pushes them.
            val pushResp = pushDirtyRows(base, programTargets)
            if (db.noteServerHistoryEditSync(pushResp.historyEditSync) > 0) pushDirtyRows(base, programTargets)

            // 2. Pull from server (full pull on initial sync, delta cursor thereafter)
            val fullProgramPull = programTargets && db.getSetting("program_targets_sync_base") != base
            val cursor = if (isInitialSync || fullProgramPull) {
                0L
            } else {
                db.getSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS)?.toLongOrNull() ?: 0L
            }
            val pulled = fetchPullBundle(base, sinceMs = cursor)
            val protectedIds = if (programTargets) emptySet() else db.programTargetTemplateIds()
            val pull = pulled.copy(templates = pulled.templates.filterNot { it.id in protectedIds })
            db.applyPulledSync(pull, preferRemoteOnInitialImport = false, inProgress = ::inProgressSessionIds)
            db.setSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS, pull.serverTimeMs.toString())
            if (fullProgramPull) db.setSetting("program_targets_sync_base", base)
            if (isInitialSync) {
                db.setSetting(LocalWorkoutEngine.SETTING_INITIAL_SERVER_IMPORT_DONE, "true")
            }

            if (pull.pendingQueuedWorkout != null) {
                deliverAndAckQueuedWorkout(base, pull.pendingQueuedWorkout)
            }
            mediaRootDir?.let { dir ->
                runCatching { syncMediaFromServer(base, dir) }
            }
            onDataPulled()
            scheduleCatalogSync(base, pull.programCatalogSha256)
        }

        val pending = runCatching { db.countDirtySyncRows() }.getOrDefault(0)
        res.onSuccess {
            val now = System.currentTimeMillis()
            lastSyncedAtMs = now
            onStatusUpdate(true, pending, now, null)
        }.onFailure { err ->
            onStatusUpdate(false, pending, lastSyncedAtMs, err.message ?: "Sync unreachable")
        }
        return res
    }

    private fun scheduleCatalogSync(base: String, fingerprint: String?) {
        if (fingerprint == null || catalogJob?.isActive == true) return
        catalogJob = scope.launch(Dispatchers.IO) {
            val enabled = { isActive && isEnabled() && serverBaseUrl() == base && catalogUnlocked() }
            try {
                db.syncCatalog(fingerprint, catalogClient, { path ->
                    check(enabled())
                    buildAuthedRequest(base + path)
                }, enabled, onPartitionCommitted = {
                    if (enabled()) onDataPulled()
                })
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                onProtocolWarning("Program catalog sync failed. Retrying on the next sync.")
            }
        }
    }

    /** Pushes dirty rows, retaining native templates until the peer can preserve their targets. */
    private suspend fun pushDirtyRows(base: String, programTargets: Boolean): com.swonal.kiosk.db.SyncPushResponse {
        if (!programTargets) {
            // A legacy pull may skip native template updates while advancing its ordinary cursor.
            db.deleteSetting("program_targets_sync_base")
        } else if (db.getSetting("program_targets_sync_base") != base) {
            // History was synced during the legacy period without native template references.
            db.markProgramLinkedSessionsDirty(db.programTargetTemplateIds())
        }
        val dirty = db.collectSyncPushRequest("tonal-kiosk")
        val protectedIds = if (programTargets) emptySet() else db.programTargetTemplateIds()
        val pushBundle = dirty.copy(
            templates = dirty.templates.filterNot { it.id in protectedIds },
            programs = dirty.programs.filterNot { program ->
                program.weeks.flatten().any { it in protectedIds } ||
                    program.run?.overrides?.values.orEmpty().any { it in protectedIds } ||
                    program.run?.extraTemplates?.values.orEmpty().any { it in protectedIds }
            },
            sessions = dirty.sessions.map { session ->
                if (session.templateId in protectedIds) session.copy(templateId = null) else session
            }
        )
        val pushReq = buildAuthedRequest("$base/api/sync/push")
            .post(SwonalJson.encodeToString(pushBundle).toRequestBody(jsonMediaType))
            .build()
        val pushRespText = withContext(Dispatchers.IO) {
            client.newCall(pushReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("Sync push HTTP ${resp.code}: ${body.take(160)}")
                body
            }
        }
        val pushResp = SwonalJson.decodeFromString(
            com.swonal.kiosk.db.SyncPushResponse.serializer(),
            pushRespText
        )
        checkRemoteProtocolVersion(pushResp.syncProtocolVersion)
        val acknowledged = pushBundle.copy(
            programs = if ("programs" in pushResp.acceptedCounts) pushBundle.programs else emptyList(),
            programShelves = if ("programShelves" in pushResp.acceptedCounts) pushBundle.programShelves else emptyList(),
            // A server that predates deletions leaves this out: keep them queued until it is updated.
            programDeletions = if ("programDeletions" in pushResp.acceptedCounts) pushBundle.programDeletions else emptyList()
        )
        db.markPushedClean(acknowledged, pushResp.exerciseIdRemap)
        return pushResp
    }

    /** The workouts in progress (active or being finished), which a pull never edits or deletes. */
    private fun inProgressSessionIds(): Set<String> = engine.inProgressSessionIds()

    suspend fun restoreFromServer(): Result<ServerRestoreResult> = syncMutex.withLock {
        if (!isEnabled()) {
            return Result.failure(IllegalStateException("Configure a Home Server URL first"))
        }
        val base = serverBaseUrl()
        val res = runCatching {
            val programTargets = checkRemoteHealthProtocol(base)
            if (!programTargets) db.deleteSetting("program_targets_sync_base")
            val protectedIds = if (programTargets) emptySet() else db.programTargetTemplateIds()
            val req = buildAuthedRequest("$base/api/sync/restore-bundle")
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            val raw = withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IOException("Restore failed HTTP ${resp.code}: ${body.take(160)}")
                    body
                }
            }
            val payload = SwonalJson.parseToJsonElement(raw).jsonObject
            val includesProgramState = payload["programs"] is JsonArray && payload["programShelves"] is JsonArray
            val bundle = SwonalJson.decodeFromString(RestoreBundleDto.serializer(), raw)
            val now = System.currentTimeMillis()
            db.applyPulledSync(
                com.swonal.kiosk.db.SyncPullResponse(
                    serverTimeMs = now,
                    users = bundle.users,
                    exercises = bundle.exercises,
                    programShelves = bundle.programShelves,
                    programs = bundle.programs,
                    programDeletions = bundle.programDeletions,
                    templates = bundle.templates.filterNot { it.id in protectedIds },
                    sessions = bundle.sessions,
                    setLogs = bundle.setLogs,
                    personalRecords = bundle.personalRecords,
                    friends = bundle.friends
                ),
                rebuildWholePrLog = true,
                inProgress = ::inProgressSessionIds
            )
            db.setSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS, now.toString())
            db.setSetting(LocalWorkoutEngine.SETTING_INITIAL_SERVER_IMPORT_DONE, "true")
            onDataPulled()
            ServerRestoreResult(includesProgramState)
        }
        val pending = runCatching { db.countDirtySyncRows() }.getOrDefault(0)
        res.onSuccess {
            val now = System.currentTimeMillis()
            lastSyncedAtMs = now
            onStatusUpdate(true, pending, now, null)
        }.onFailure { err ->
            onStatusUpdate(false, pending, lastSyncedAtMs, err.message ?: "Restore failed")
        }
        return res
    }

    fun forwardTelemetry(frame: TelemetryFrame) {
        val ws = syncWs ?: return
        if (!wsConnected) return
        val now = System.currentTimeMillis()
        if (now - lastTelemetrySentMs.get() < 500L) return
        lastTelemetrySentMs.set(now)
        val frameObj = SwonalJson.encodeToJsonElement(TelemetryFrame.serializer(), frame).jsonObject
        val json = SwonalJson.encodeToString(
            buildJsonObject {
                put("type", "telemetry")
                put("timestamp", now / 1000.0)
                for ((k, v) in frameObj) {
                    put(k, v)
                }
            }
        )
        runCatching { ws.send(json) }
    }

    fun forwardSessionEvent(eventType: String, payload: JsonObject) {
        val ws = syncWs ?: return
        if (!wsConnected) return
        val msg = SwonalJson.encodeToString(
            buildJsonObject {
                put("type", "session_event")
                put("eventType", eventType)
                put("payload", payload)
            }
        )
        runCatching { ws.send(msg) }
    }

    fun forwardHeartRate(snapshot: com.swonal.kiosk.heartrate.HeartRateLiveSnapshot?) {
        val ws = syncWs ?: return
        if (!wsConnected) return
        val msg = SwonalJson.encodeToString(
            buildJsonObject {
                put("type", "heart_rate")
                if (snapshot != null) {
                    put(
                        "heartRate",
                        SwonalJson.encodeToJsonElement(
                            com.swonal.kiosk.heartrate.HeartRateLiveSnapshot.serializer(),
                            snapshot
                        )
                    )
                } else {
                    put("heartRate", kotlinx.serialization.json.JsonNull)
                }
            }
        )
        runCatching { ws.send(msg) }
    }

    private suspend fun fetchPullBundle(base: String, sinceMs: Long): com.swonal.kiosk.db.SyncPullResponse {
        val req = buildAuthedRequest("$base/api/sync/pull?since=$sinceMs").get().build()
        val raw = withContext(Dispatchers.IO) {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("Sync pull HTTP ${resp.code}: ${body.take(160)}")
                body
            }
        }
        val pullResp = SwonalJson.decodeFromString(com.swonal.kiosk.db.SyncPullResponse.serializer(), raw)
        checkRemoteProtocolVersion(pullResp.syncProtocolVersion)
        return pullResp
    }

    internal fun checkRemoteProtocolVersion(remoteVersion: Int?) {
        if (remoteVersion == null || remoteVersion <= SYNC_PROTOCOL_VERSION) return
        if (warnedProtocolVersion == remoteVersion) return
        warnedProtocolVersion = remoteVersion
        onProtocolWarning(
            "Remote sync server advertises syncProtocolVersion=$remoteVersion " +
                "(local kiosk supports $SYNC_PROTOCOL_VERSION). " +
                "Continuing sync in best-effort compatibility mode; consider updating the Swonal kiosk app."
        )
    }

    private suspend fun checkRemoteHealthProtocol(base: String): Boolean {
        val req = buildAuthedRequest("$base/api/health").get().build()
        return try {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val body = resp.body?.string().orEmpty()
                    val obj = runCatching { SwonalJson.parseToJsonElement(body).jsonObject }.getOrNull()
                        ?: return@use false
                    val remoteVersion = obj["syncProtocolVersion"]?.jsonPrimitive?.intOrNull
                    checkRemoteProtocolVersion(remoteVersion)
                    obj["programTargetsSync"]?.jsonPrimitive?.booleanOrNull == true
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun deliverAndAckQueuedWorkout(base: String, payload: QueuedWorkoutPayload) {
        onWorkoutQueued(payload)
        val ackJson = SwonalJson.encodeToString(
            buildJsonObject {
                put("templateId", payload.templateId)
                put("queuedAt", payload.queuedAt)
            }
        )
        val req = buildAuthedRequest("$base/api/sync/ack-queued-workout")
            .post(ackJson.toRequestBody(jsonMediaType))
            .build()
        runCatching {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().close()
            }
        }
    }

    private fun buildAuthedRequest(url: String): Request.Builder {
        val b = Request.Builder().url(url).header("X-Swonal-Program-Targets", "1")
        prefs.apiToken?.takeIf { it.isNotBlank() }?.let { tok ->
            b.header("Authorization", "Bearer $tok")
        }
        prefs.sessionCookie?.takeIf { it.isNotBlank() }?.let { cookie ->
            b.header("Cookie", cookie)
        }
        return b
    }

    private fun openSyncSocket() {
        val base = serverBaseUrl()
        if (base.isBlank()) return
        val wsUrl = when {
            base.startsWith("https://", ignoreCase = true) -> "wss://${base.removePrefix("https://")}/ws/sync"
            base.startsWith("http://", ignoreCase = true) -> "ws://${base.removePrefix("http://")}/ws/sync"
            else -> return
        }
        val req = buildAuthedRequest(wsUrl).build()
        syncWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wsConnected = true
                scope.launch(Dispatchers.IO) {
                    val dirty = runCatching { db.countDirtySyncRows() }.getOrDefault(0)
                    onStatusUpdate(true, dirty, lastSyncedAtMs, null)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { SwonalJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "sync_poke" -> requestDebouncedSync()
                    "workout_queued" -> {
                        val wEl = obj["workout"] ?: return
                        val payload = runCatching {
                            SwonalJson.decodeFromJsonElement(QueuedWorkoutPayload.serializer(), wEl)
                        }.getOrNull() ?: return
                        scope.launch(Dispatchers.IO) {
                            onWorkoutQueued(payload)
                            val ackMsg = SwonalJson.encodeToString(
                                buildJsonObject {
                                    put("type", "ack_queued_workout")
                                    put("queuedAt", payload.queuedAt)
                                }
                            )
                            runCatching { webSocket.send(ackMsg) }
                        }
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                wsConnected = false
                if (syncWs === webSocket) syncWs = null
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                wsConnected = false
                if (syncWs === webSocket) syncWs = null
            }
        })
    }

    /**
     * Fetches `/api/media/manifest` from the paired sync server and caches any missing or changed
     * exercise form media assets into `<rootDir>/media/<filename>` atomically on [Dispatchers.IO].
     */
    internal suspend fun syncMediaFromServer(base: String, rootDir: java.io.File): Int = withContext(Dispatchers.IO) {
        val manifestReq = buildAuthedRequest("$base/api/media/manifest").get().build()
        val manifestBody = client.newCall(manifestReq).execute().use { resp ->
            if (resp.code == 404) return@withContext 0 // older server without media manifest
            if (!resp.isSuccessful) return@withContext 0
            resp.body?.string().orEmpty()
        }
        val rootObj = runCatching { SwonalJson.parseToJsonElement(manifestBody).jsonObject }.getOrNull()
            ?: return@withContext 0
        val filesArr = rootObj["files"] as? kotlinx.serialization.json.JsonArray ?: return@withContext 0
        val mediaDir = java.io.File(rootDir, "media").apply { mkdirs() }
        var downloaded = 0

        for (el in filesArr) {
            val obj = el as? kotlinx.serialization.json.JsonObject ?: continue
            val relPath = obj["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val expectedSha = obj["sha256"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
            val sizeBytes = obj["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L
            if (!SAFE_MEDIA_REL_PATH.matches(relPath) || relPath.contains("..")) continue
            if (sizeBytes <= 0L || sizeBytes > MAX_SYNC_MEDIA_BYTES) continue
            val fileName = relPath.removePrefix("media/")
            val dest = java.io.File(mediaDir, fileName)
            if (dest.isFile && expectedSha.isNotEmpty() && sha256Hex(dest) == expectedSha) {
                continue
            }
            val dlReq = buildAuthedRequest("$base/$relPath").get().build()
            val tmp = java.io.File(mediaDir, ".sync-${System.nanoTime()}-$fileName.tmp")
            try {
                val ok = client.newCall(dlReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val bodyStream = resp.body?.byteStream() ?: return@use false
                    java.io.FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = bodyStream.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_SYNC_MEDIA_BYTES) return@use false
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                    true
                }
                if (ok && (expectedSha.isEmpty() || sha256Hex(tmp) == expectedSha)) {
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        runCatching { tmp.delete() }
                    }
                    downloaded++
                } else {
                    runCatching { tmp.delete() }
                }
            } catch (_: Exception) {
                runCatching { tmp.delete() }
            }
        }
        downloaded
    }

    private fun sha256Hex(file: java.io.File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        java.io.FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "CloudSyncManager"
        private val SAFE_MEDIA_REL_PATH = Regex("^media/[A-Za-z0-9._-]{1,128}$")
        private const val MAX_SYNC_MEDIA_BYTES = 50L * 1024L * 1024L

        /**
         * Monotonic sync wire protocol version shared with `packages/server-app` (`SYNC_PROTOCOL_VERSION`).
         * Additive fields remain backward-compatible within the same version; bump only on breaking changes.
         */
        const val SYNC_PROTOCOL_VERSION = 1
    }
}
