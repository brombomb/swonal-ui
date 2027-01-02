package com.swonal.kiosk.server

import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.LOAD_REFUSED_ENGAGED
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.net.MotorSend
import com.swonal.kiosk.net.StepLoadStatus
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.util.CryptoCompat
import com.swonal.kiosk.util.IdleActivityTracker
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

class PayloadTooLargeException(message: String = "Request payload too large") : RuntimeException(message)

/**
 * Embedded LAN HTTP & WebSocket server running directly inside Android on port 3000 (configurable).
 * Powers 100% standalone Kiosk internal web views (/history, /settings, /admin), Phone Companion
 * (/companion), local /ws real-time updates, and bundled media form diagrams with zero central server.
 */
class EmbeddedSwonalServer(
    val repo: SwonalRepository,
    port: Int = 53013,
    val mediaDir: File,
    private val webAssetOpener: (String) -> InputStream?,
    private val mediaAssetOpener: (String) -> InputStream?,
    private val allowTestRemoteIpHeader: Boolean = false,
    val caCertPemProvider: (() -> String?)? = null,
    private val secureCompanion: Boolean = false,
    private val authSessions: ConcurrentHashMap<String, AuthSession> = ConcurrentHashMap()
) : NanoWSD("0.0.0.0", port) {

    data class AuthSession(val expiresAt: Long, val generation: Long)

    data class RequestAuthContext(
        val isLoopback: Boolean,
        val authenticated: Boolean,
        val authEnabled: Boolean,
        val hasValidCredentials: Boolean = false,
        val hasValidSessionCookie: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val router = EmbeddedApiRouter(this, repo)
    private val sockets = CopyOnWriteArraySet<SwonalWsClient>()
    private var broadcastJob: Job? = null
    private val clientTransport = ThreadLocal<Socket>()
    @Volatile private var tlsServerSocket: AbortableTlsServerSocket? = null

    fun makeAbortableSecure(tls: LocalTlsCertManager.ServerTls) {
        setServerSocketFactory {
            AbortableTlsServerSocket(tls.transportFactory).also { tlsServerSocket = it }
        }
    }

    override fun createClientHandler(socket: Socket, inputStream: InputStream): ClientHandler =
        object : ClientHandler(inputStream, socket) {
            override fun run() {
                // NanoHTTPD serves the upgrade and reads the WebSocket on this client thread.
                clientTransport.set(socket)
                try {
                    super.run()
                } finally {
                    clientTransport.remove()
                }
            }
        }

    /** This instance must still own the bound port before it can serve a native History page. */
    internal val runningWebPort: Int?
        get() = listeningPort.takeIf { it > 0 && isAlive }

    fun startServer() {
        mediaDir.mkdirs()
        start(60_000, true)
        broadcastJob?.cancel()
        broadcastJob = scope.launch {
            repo.wsBroadcastFlow.collect { frameText ->
                broadcastRawWsFrame(frameText)
            }
        }
    }

    fun stopServer() {
        broadcastJob?.cancel()
        broadcastJob = null
        // NanoWSD's graceful close synchronizes on sendFrame, which a stalled client can hold
        // while writing telemetry. NanoHTTPD.stop closes the client transports directly, releasing
        // blocked sends and letting the reader invoke the usual onClose disconnect safety check.
        runCatching { stop() }
        sockets.clear()
        scope.cancel()
    }

    fun broadcastRawWsFrame(rawJson: String) {
        for (client in sockets) {
            if (!client.isOpen) {
                sockets.remove(client)
                continue
            }
            val ok = runCatching { client.send(rawJson) }.isSuccess
            if (!ok) {
                sockets.remove(client)
            }
        }
    }

    fun broadcastWsEvent(type: String, builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) {
        val text = SwonalJson.encodeToString(
            buildJsonObject {
                put("type", type)
                builder()
            }
        )
        broadcastRawWsFrame(text)
    }

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.orEmpty()
        if (isWebsocketRequested(session)) {
            val origin = session.headers["origin"]
            if (origin != null && !isAllowedOrigin(origin)) {
                return textResponse(Response.Status.FORBIDDEN, "CORS origin not allowed")
            }
            if (path != "/ws" && !path.startsWith("/ws/")) {
                return applyCors(session, textResponse(Response.Status.NOT_FOUND, "Unknown WebSocket path"))
            }
            val auth = runBlocking { checkRequestAuth(session) }
            if (!auth.authenticated) {
                return applyCors(session, jsonError(Response.Status.UNAUTHORIZED, "Authentication required"))
            }
            return super.serve(session)
        }
        return serveHttp(session)
    }

    override fun serveHttp(session: IHTTPSession): Response {
        val cameraPost = session.uri == "/api/trainer-camera" && session.method == Method.POST
        val origin = session.headers["origin"]
        if (origin != null && !isAllowedOrigin(origin)) {
            return textResponse(Response.Status.FORBIDDEN, "CORS origin not allowed")
                .apply { if (cameraPost) closeConnection(true) }
        }
        if (session.method == Method.OPTIONS) {
            val preflight = newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "")
            return applyCors(session, preflight)
        }

        val response = try {
            val rawPath = session.uri ?: "/"
            when {
                // One fixed, write-only action. Never grant a session, open a socket or dispatch a payload.
                rawPath == "/api/emergency/weight-off" && session.method == Method.POST -> {
                    val result = if (session.headers["x-swonal-emergency"] != "disable_weight") {
                        jsonError(Response.Status.BAD_REQUEST, "Expected emergency weight off")
                    } else if (!isLoopbackClient(session) && !runBlocking { checkRequestAuth(session) }.hasValidCredentials) {
                        jsonError(Response.Status.UNAUTHORIZED, "Authentication required")
                    } else {
                        repo.disableWeight()
                        newFixedLengthResponse(Response.Status.ACCEPTED, MIME_PLAINTEXT, "")
                    }
                    result.apply { closeConnection(true) } // No request body is consumed.
                }
                rawPath == "/api/trainer-camera" -> handleTrainerCamera(session)
                rawPath == "/api" || rawPath.startsWith("/api/") -> {
                    // Mutating requests are user actions; GET polling from idle phones must not keep the screen on.
                    if (session.method != Method.GET && session.method != Method.HEAD) {
                        IdleActivityTracker.noteActivity()
                    }
                    handleApi(session, rawPath)
                }
                rawPath.startsWith("/media/") -> handleMediaRequest(rawPath, session)
                rawPath == "/agent-setup" -> handleAgentSetupPage()
                else -> handleStaticWebRequest(rawPath)
            }
        } catch (tooBig: PayloadTooLargeException) {
            jsonError(Response.Status.PAYLOAD_TOO_LARGE, tooBig.message ?: "Payload too large")
                .apply { closeConnection(true) }
        } catch (unknown: UnknownExerciseException) {
            // Same body as the server app: error + unknownExerciseIds + missingExercises.
            jsonResponse(Response.Status.BAD_REQUEST, SwonalJson.encodeToString(JsonObject.serializer(), unknown.toJson()))
        } catch (arg: IllegalArgumentException) {
            jsonError(Response.Status.BAD_REQUEST, arg.message ?: "Bad request")
        } catch (t: Throwable) {
            jsonError(Response.Status.INTERNAL_ERROR, t.message ?: "Internal server error")
                .apply { closeConnection(true) }
        }
        // Errors may be returned before the request body has been fully read.
        if (cameraPost && response.status != Response.Status.NO_CONTENT) response.closeConnection(true)
        return applyCors(session, response)
    }

    private fun handleTrainerCamera(session: IHTTPSession): Response {
        val noContent = { newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "").apply {
            addHeader("Cache-Control", "no-store")
        } }
        if (!secureCompanion) return jsonError(Response.Status.NOT_FOUND, "Trainer camera requires HTTPS")
        if (session.method != Method.GET && session.method != Method.POST) {
            return jsonError(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")
        }
        if (session.method == Method.POST) {
            val origin = session.headers["origin"]
            val host = session.headers["host"]
            if (host.isNullOrBlank() || !origin.equals("https://$host", ignoreCase = true)) {
                return jsonError(Response.Status.FORBIDDEN, "Open the trainer's HTTPS Companion")
            }
        }
        val generation = repo.localEngine.authSessionGeneration
        val auth = runBlocking { checkRequestAuth(session) }
        if (!auth.authEnabled || !auth.hasValidSessionCookie || repo.uiStateFlow.value.authRequired) {
            return jsonError(Response.Status.UNAUTHORIZED, "Enable Passcode Lock on the trainer and sign in")
        }
        if (session.method == Method.GET) return noContent()

        val preview = repo.trainerCamera
        if (!repo.isUiAliveForWatchdog()) {
            return jsonError(Response.Status.SERVICE_UNAVAILABLE, "Open the workout screen on the trainer")
        }
        val receivedAt = android.os.SystemClock.elapsedRealtime()
        val admission = preview.admit(receivedAt) ?: return noContent().apply { closeConnection(true) }
        val body = runCatching {
            val text = readRequestBody(session, TrainerCameraPreview.MAX_REQUEST_BYTES)
            SwonalJson.parseToJsonElement(text).jsonObject
        }.getOrElse { error ->
            if (error is PayloadTooLargeException) throw error
            return jsonError(Response.Status.BAD_REQUEST, "Invalid camera frame")
        }
        fun value(key: String) = (body[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val profileId = value("profile")
        if (profileId == null || profileId != repo.uiStateFlow.value.activeUser?.id) {
            return jsonError(Response.Status.FORBIDDEN, "Choose the active trainer profile")
        }
        val encoded = value("jpeg") ?: return jsonError(Response.Status.BAD_REQUEST, "Missing camera frame")
        val image = preview.decode(encoded) ?: return jsonError(Response.Status.BAD_REQUEST, "Invalid camera image")
        if (!repo.isUiAliveForWatchdog() || profileId != repo.uiStateFlow.value.activeUser?.id ||
            android.os.SystemClock.elapsedRealtime() - receivedAt >= TrainerCameraPreview.FRESH_MS
        ) return noContent()
        val metrics = (body["metrics"] as? JsonObject)?.let { values ->
            fun metric(key: String, limit: Int) = (values[key] as? JsonPrimitive)
                ?.takeIf { it.isString }?.contentOrNull.orEmpty().take(limit).filterNot { it.isISOControl() }
            TrainerCameraPreview.Metrics(metric("reps", 17), metric("timing", 10), metric("joint", 10), metric("cue", 8))
        }
        // Parsing or decoding may have yielded while the passcode changed. Serialize the final
        // credential check and publication with configuration, and recheck the active profile.
        val accepted = runBlocking {
            repo.localEngine.withAuthGeneration(generation) {
                val current = checkRequestAuth(session)
                if (!current.authEnabled || !current.hasValidSessionCookie || repo.uiStateFlow.value.authRequired) {
                    false
                } else {
                    if (repo.isUiAliveForWatchdog() && profileId == repo.uiStateFlow.value.activeUser?.id &&
                        android.os.SystemClock.elapsedRealtime() - receivedAt < TrainerCameraPreview.FRESH_MS
                    ) preview.publish(admission, TrainerCameraPreview.Frame(profileId, image, metrics, receivedAt, generation))
                    true
                }
            }
        }
        if (!accepted) return jsonError(Response.Status.UNAUTHORIZED, "Trainer camera authorization changed")
        return noContent()
    }

    private fun handleApi(session: IHTTPSession, path: String): Response {
        val publicApiPath = path == "/api/health" ||
            path == "/api/auth/status" ||
            path == "/api/auth/login" ||
            path == "/api/auth/logout" ||
            path == "/api/spotify/callback" ||
            path == "/api/tls/ca.crt"

        return router.dispatch(session, path) {
            checkRequestAuth(session).takeIf { publicApiPath || it.authenticated }
        }.apply {
            if (path == "/api/auth/configure" && session.method == Method.POST &&
                status == Response.Status.UNAUTHORIZED
            ) closeConnection(true)
        }
    }

    private fun handleMediaRequest(rawPath: String, session: IHTTPSession): Response {
        val relEncoded = rawPath.removePrefix("/media/")
        val rel = runCatching { URLDecoder.decode(relEncoded, "UTF-8") }.getOrNull()
            ?: return textResponse(Response.Status.BAD_REQUEST, "Malformed media path")
        if (rel.isBlank() || rel.contains("..") || rel.contains("\\") || rel.contains('\u0000') || rel.startsWith("/")) {
            return textResponse(Response.Status.FORBIDDEN, "Invalid media path")
        }

        val canonicalBase = mediaDir.canonicalFile
        val targetFile = File(canonicalBase, rel).canonicalFile
        val expectedPrefix = canonicalBase.path.trimEnd(File.separatorChar) + File.separator
        if (!targetFile.path.startsWith(expectedPrefix)) {
            return textResponse(Response.Status.FORBIDDEN, "Path traversal rejected")
        }
        val catalogClip = targetFile.name.startsWith("program-", ignoreCase = true) &&
            targetFile.name.endsWith(".mp4", ignoreCase = true)
        if (catalogClip) {
            val auth = runBlocking { checkRequestAuth(session) }
            if (!auth.hasValidCredentials && !(auth.isLoopback && auth.authenticated)) {
                return jsonError(Response.Status.UNAUTHORIZED, "Authentication required")
            }
        }
        if (targetFile.exists() && targetFile.isFile) {
            val stream = FileInputStream(targetFile)
            return newChunkedResponse(Response.Status.OK, guessMimeType(rel), stream).apply {
                addHeader("Cache-Control", if (catalogClip) "private, no-store" else "public, max-age=3600")
                if (rel.endsWith(".svg", ignoreCase = true)) {
                    addHeader("Content-Security-Policy", "default-src 'none'; sandbox")
                    addHeader("X-Content-Type-Options", "nosniff")
                }
            }
        }

        // Single-segment fallback to APK bundled SVG diagrams in assets/media/
        if (!rel.contains('/') && SAFE_SINGLE_FILE.matches(rel)) {
            val assetStream = mediaAssetOpener(rel)
            if (assetStream != null) {
                return newChunkedResponse(Response.Status.OK, guessMimeType(rel), assetStream).apply {
                    addHeader("Cache-Control", "public, max-age=86400")
                }
            }
        }
        return textResponse(Response.Status.NOT_FOUND, "Media file not found")
    }

    private fun handleStaticWebRequest(rawPath: String): Response {
        val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrNull()
            ?: return textResponse(Response.Status.BAD_REQUEST, "Malformed path")
        if (decoded.contains("..") || decoded.contains("\\") || decoded.contains('\u0000')) {
            return textResponse(Response.Status.FORBIDDEN, "Invalid path")
        }
        val clean = decoded.trimStart('/')
        val hasExtension = clean.contains('.') && !clean.endsWith("/")
        if (hasExtension) {
            val assetStream = webAssetOpener(clean)
            if (assetStream != null) {
                val res = newChunkedResponse(Response.Status.OK, guessMimeType(clean), assetStream)
                if (clean.startsWith("assets/")) {
                    res.addHeader("Cache-Control", "public, max-age=31536000, immutable")
                } else {
                    res.addHeader("Cache-Control", "no-store")
                }
                return res
            }
            return textResponse(Response.Status.NOT_FOUND, "Asset not found")
        }

        val indexStream = webAssetOpener("index.html")
            ?: return textResponse(
                Response.Status.OK,
                """<!DOCTYPE html><html><body style="font-family:sans-serif;background:#0A0D14;color:#E2E8F0;padding:24px;"><h2>Swonal Standalone Server Ready</h2><p>Web SPA assets not bundled yet.</p></body></html>""",
                mimeType = "text/html; charset=utf-8"
            )
        return newChunkedResponse(Response.Status.OK, "text/html; charset=utf-8", indexStream).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun handleAgentSetupPage(): Response {
        val html = """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Swonal — Converse with Agent Setup</title>
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background:#090d14; color:#e2e8f0; margin:0; padding:24px; }
    .card { max-width:560px; margin:0 auto; background:#121824; border:1px solid #243044; border-radius:16px; padding:22px; }
    h1 { font-size:20px; margin:0 0 6px; }
    p.sub { color:#94a3b8; font-size:13px; margin:0 0 18px; }
    label { display:block; font-size:12px; font-weight:600; color:#cbd5e1; margin:12px 0 5px; }
    input[type="text"], input[type="password"], select { width:100%; box-sizing:border-box; padding:11px 12px; border-radius:10px; border:1px solid #2c3b52; background:#0b1019; color:#f8fafc; font-size:14px; }
    .row { display:flex; gap:10px; margin-top:16px; flex-wrap:wrap; }
    button { flex:1; min-width:140px; padding:12px 14px; border:none; border-radius:10px; font-weight:700; font-size:14px; cursor:pointer; }
    .primary { background:#00e5ff; color:#041019; }
    .secondary { background:#1e293b; color:#e2e8f0; border:1px solid #334155; }
    .chk { display:flex; align-items:center; gap:8px; margin-top:12px; font-size:13px; color:#cbd5e1; }
    .status { margin-top:14px; padding:10px 12px; border-radius:10px; font-size:13px; display:none; }
    .ok { display:block; background:#063125; color:#6ee7b7; border:1px solid #0f766e; }
    .err { display:block; background:#3b1116; color:#fda4af; border:1px solid #be123c; }
    .unlock { display:none; margin-bottom:16px; padding:12px; border-radius:10px; background:#1b2232; border:1px solid #334155; }
  </style>
</head>
<body>
  <div class="card">
    <h1>Converse with Agent (Hermes Setup)</h1>
    <p class="sub">Configure your Hermes Gateway from a laptop or phone browser instead of typing on the Tonal screen.</p>

    <div id="unlockBox" class="unlock">
      <label for="passcode">Tonal Passcode Required</label>
      <div class="row" style="margin-top:6px;">
        <input id="passcode" type="password" placeholder="Enter Tonal passcode" />
        <button class="primary" style="flex:0 0 auto;" onclick="unlock()">Unlock</button>
      </div>
    </div>

    <label for="hermesUrl">Hermes Gateway URL</label>
    <input id="hermesUrl" type="text" placeholder="http://10.0.0.10:9119" />

    <label for="hermesToken">Auth (user:pass or Bearer Token — leave blank to keep existing)</label>
    <input id="hermesToken" type="password" placeholder="admin:your-password (or bearer token)" />

    <label for="sessionId">Session ID</label>
    <input id="sessionId" type="text" value="current" placeholder="current" />

    <label for="ttsMode">Voice Output Mode</label>
    <select id="ttsMode">
      <option value="hermes_audio">Hermes Voice (/api/audio/speak + Fallback)</option>
      <option value="device_tts">On-Device Android TTS Only</option>
    </select>

    <label class="chk"><input id="handsFree" type="checkbox" checked /> Hands-free continuous listening</label>
    <label class="chk"><input id="injectCtx" type="checkbox" checked /> Include live Tonal workout context</label>

    <div class="row">
      <button class="primary" onclick="saveConfig()">Save Settings</button>
      <button class="secondary" onclick="testConfig()">Test Hermes Connection</button>
    </div>
    <div id="statusBox" class="status"></div>
  </div>
  <script>
    const statusBox = document.getElementById('statusBox');
    function showStatus(ok, msg) {
      statusBox.className = 'status ' + (ok ? 'ok' : 'err');
      statusBox.textContent = msg;
    }
    async function loadConfig() {
      const r = await fetch('/api/agent-call/config');
      if (r.status === 401) {
        document.getElementById('unlockBox').style.display = 'block';
        return;
      }
      if (!r.ok) return showStatus(false, 'Failed to load config (HTTP ' + r.status + ')');
      document.getElementById('unlockBox').style.display = 'none';
      const c = await r.json();
      document.getElementById('hermesUrl').value = c.hermesBaseUrl || '';
      document.getElementById('sessionId').value = c.hermesSessionId || 'current';
      document.getElementById('ttsMode').value = c.ttsMode || 'hermes_audio';
      document.getElementById('handsFree').checked = c.handsFree !== false;
      document.getElementById('injectCtx').checked = c.injectWorkoutContext !== false;
      if (c.hasToken && c.tokenHint) {
        document.getElementById('hermesToken').placeholder = 'Saved (' + c.tokenHint + ') — leave blank to keep';
      }
    }
    async function unlock() {
      const passcode = document.getElementById('passcode').value;
      const r = await fetch('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ passcode })
      });
      if (r.ok) { await loadConfig(); showStatus(true, 'Unlocked.'); }
      else { showStatus(false, 'Incorrect passcode.'); }
    }
    async function saveConfig() {
      const body = {
        backend: 'hermes',
        hermesBaseUrl: document.getElementById('hermesUrl').value.trim(),
        hermesSessionId: document.getElementById('sessionId').value.trim() || 'current',
        ttsMode: document.getElementById('ttsMode').value,
        handsFree: document.getElementById('handsFree').checked,
        injectWorkoutContext: document.getElementById('injectCtx').checked
      };
      const tok = document.getElementById('hermesToken').value.trim();
      if (tok) body.hermesToken = tok;
      try {
        const r = await fetch('/api/agent-call/config', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(body)
        });
        const data = await r.json().catch(() => ({}));
        if (!r.ok) {
          showStatus(false, data.error || ('Save failed (HTTP ' + r.status + ')'));
          return false;
        }
        document.getElementById('hermesToken').value = '';
        if (data.tokenHint) document.getElementById('hermesToken').placeholder = 'Saved (' + data.tokenHint + ') — leave blank to keep';
        showStatus(true, 'Saved! Tap Call Agent on the Tonal whenever ready.');
        return true;
      } catch (e) {
        showStatus(false, 'Save failed: ' + (e && e.message ? e.message : 'network error'));
        return false;
      }
    }
    async function testConfig() {
      const saved = await saveConfig();
      if (!saved) return;
      showStatus(true, 'Testing Hermes Gateway...');
      try {
        const r = await fetch('/api/agent-call/test', { method: 'POST' });
        const data = await r.json().catch(() => ({}));
        showStatus(Boolean(data.ok), data.message || ('Test failed (HTTP ' + r.status + ')'));
      } catch (e) {
        showStatus(false, 'Test failed: ' + (e && e.message ? e.message : 'network error'));
      }
    }
    loadConfig();
  </script>
</body>
</html>
""".trimIndent()
        return textResponse(Response.Status.OK, html, mimeType = "text/html; charset=utf-8").apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    suspend fun checkRequestAuth(session: IHTTPSession): RequestAuthContext {
        val isLoop = isLoopbackClient(session)
        val sessionId = extractSessionCookie(session)
        val now = System.currentTimeMillis()
        var validCookie = false
        if (!sessionId.isNullOrBlank()) {
            val authSession = authSessions[sessionId]
            if (authSession != null && authSession.expiresAt > now &&
                authSession.generation == repo.localEngine.authSessionGeneration
            ) {
                validCookie = true
            } else if (authSession != null) {
                authSessions.remove(sessionId, authSession)
            }
        }
        val (status, hasCredentials) = repo.localEngine.authenticateRequest(
            isLoopbackClient = isLoop,
            hasValidCookie = validCookie,
            bearerToken = extractBearerToken(session)
        )
        return RequestAuthContext(
            isLoopback = isLoop,
            authenticated = status.authenticated,
            authEnabled = status.enabled,
            hasValidCredentials = hasCredentials,
            hasValidSessionCookie = validCookie
        )
    }

    internal fun isRequestStillAuthenticated(session: IHTTPSession): Boolean {
        val cookie = extractSessionCookie(session)?.let { authSessions[it] }
        val validCookie = cookie != null && cookie.expiresAt > System.currentTimeMillis() &&
            cookie.generation == repo.localEngine.authSessionGeneration
        return repo.localEngine.authenticateCachedRequest(
            isLoopbackClient(session), validCookie, extractBearerToken(session)
        )
    }

    fun issueAuthSessionCookie(generation: Long = repo.localEngine.authSessionGeneration): String {
        val sid = CryptoCompat.randomHex(24)
        authSessions[sid] = AuthSession(System.currentTimeMillis() + SESSION_TTL_MS, generation)
        return sid
    }

    fun revokeAuthSessionCookie(session: IHTTPSession) {
        val sid = extractSessionCookie(session)
        if (!sid.isNullOrBlank()) {
            authSessions.remove(sid)
        }
    }

    fun sessionCookieHeader(value: String, maxAgeSeconds: Long): String {
        val secure = if (secureCompanion) "; Secure" else ""
        return "$sessionCookieName=$value; Path=/; HttpOnly; SameSite=Lax; Max-Age=$maxAgeSeconds$secure"
    }

    private val sessionCookieName = if (secureCompanion) "__Host-$COOKIE_NAME" else COOKIE_NAME

    private fun extractSessionCookie(session: IHTTPSession): String? {
        val cookieHeader = session.headers["cookie"] ?: return null
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val name = part.substring(0, eq).trim()
                if (name == sessionCookieName) {
                    return part.substring(eq + 1).trim()
                }
            }
        }
        return null
    }

    private fun extractBearerToken(session: IHTTPSession): String? {
        val auth = session.headers["authorization"]
        if (!auth.isNullOrBlank() && auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim()
        }
        return null
    }

    private fun isLoopbackClient(session: IHTTPSession): Boolean {
        val rawIp = if (allowTestRemoteIpHeader) {
            session.headers["x-swonal-test-remote-ip"] ?: session.remoteIpAddress
        } else {
            session.remoteIpAddress
        }.orEmpty().trim()
        return rawIp == "127.0.0.1" ||
            rawIp == "::1" ||
            rawIp == "0:0:0:0:0:0:0:1" ||
            rawIp.equals("localhost", ignoreCase = true)
    }

    fun readRequestBody(session: IHTTPSession, maxBytes: Long = DEFAULT_JSON_MAX_BYTES): String {
        if (session.method !in setOf(Method.POST, Method.PUT, Method.PATCH, Method.DELETE)) {
            return ""
        }
        val rawLen = session.headers["content-length"]?.trim()
        val contentLength = if (!rawLen.isNullOrEmpty()) {
            rawLen.toLongOrNull()?.takeIf { it >= 0L }
                ?: throw IllegalArgumentException("Invalid Content-Length header")
        } else {
            null
        }
        if (contentLength != null && contentLength > maxBytes) {
            throw PayloadTooLargeException("Body exceeds max limit (${maxBytes / (1024 * 1024)} MB)")
        }
        val transferEncoding = session.headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        if (transferEncoding.contains("chunked")) {
            return readChunkedBounded(session.inputStream, maxBytes)
        }
        val len = contentLength ?: return ""
        if (len == 0L) return ""
        return readFixedBounded(session.inputStream, len, maxBytes)
    }

    private fun readFixedBounded(stream: InputStream, expectedBytes: Long, maxBytes: Long): String {
        val out = ByteArrayOutputStream(minOf(expectedBytes, 8192L).toInt())
        val buf = ByteArray(8192)
        var remaining = expectedBytes
        var total = 0L
        while (remaining > 0L) {
            val toRead = minOf(remaining, buf.size.toLong()).toInt()
            val n = stream.read(buf, 0, toRead)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw PayloadTooLargeException("Body exceeds max limit (${maxBytes / (1024 * 1024)} MB)")
            }
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun readChunkedBounded(stream: InputStream, maxBytes: Long): String {
        val out = ByteArrayOutputStream(4096)
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val sizeLine = readCrLfLine(stream, 1024) ?: break
            val hexLen = sizeLine.substringBefore(';').trim()
            if (hexLen.isEmpty()) continue
            val chunkSize = hexLen.toLongOrNull(16)?.takeIf { it >= 0L }
                ?: throw IllegalArgumentException("Malformed HTTP chunk header")
            if (chunkSize == 0L) {
                while (true) {
                    val trailer = readCrLfLine(stream, 1024)
                    if (trailer.isNullOrEmpty()) break
                }
                break
            }
            if (total + chunkSize > maxBytes) {
                throw PayloadTooLargeException("Body exceeds max limit (${maxBytes / (1024 * 1024)} MB)")
            }
            var remaining = chunkSize
            while (remaining > 0L) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val n = stream.read(buf, 0, toRead)
                if (n <= 0) throw IllegalArgumentException("Unexpected EOF in chunked request body")
                out.write(buf, 0, n)
                total += n
                remaining -= n
            }
            readCrLfLine(stream, 8)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun readCrLfLine(stream: InputStream, maxLineLen: Int): String? {
        val sb = StringBuilder()
        var prevCr = false
        while (sb.length < maxLineLen) {
            val b = stream.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                return if (prevCr && sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.substring(0, sb.length - 1)
                } else {
                    sb.toString()
                }
            }
            prevCr = (b == '\r'.code)
            sb.append(b.toChar())
        }
        throw IllegalArgumentException("Malformed HTTP chunk line")
    }

    fun jsonResponse(status: Response.Status, bodyJson: String): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", bodyJson).apply {
            addHeader("Cache-Control", "no-store")
        }

    fun jsonError(status: Response.Status, message: String): Response =
        jsonResponse(status, SwonalJson.encodeToString(buildJsonObject { put("error", message) }))

    fun textResponse(
        status: Response.Status,
        body: String,
        mimeType: String = "text/plain; charset=utf-8"
    ): Response = newFixedLengthResponse(status, mimeType, body)

    fun fileAttachmentResponse(file: File, downloadName: String, contentType: String): Response {
        val autoDeleteStream = object : FilterInputStream(FileInputStream(file)) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    runCatching { file.delete() }
                }
            }
        }
        return newChunkedResponse(Response.Status.OK, contentType, autoDeleteStream).apply {
            addHeader("Content-Disposition", "attachment; filename=\"$downloadName\"")
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun isAllowedOrigin(origin: String): Boolean {
        val url = runCatching { URL(origin) }.getOrNull() ?: return false
        val proto = url.protocol.lowercase(Locale.US)
        if (proto != "http" && proto != "https") return false
        val host = url.host.orEmpty().lowercase(Locale.US).removePrefix("[").removeSuffix("]")
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) {
            return true
        }
        if (LAN_V4_10.matches(host) || LAN_V4_192.matches(host) || LAN_V4_172.matches(host)) {
            return true
        }
        val publicOverride = runBlocking { runCatching { repo.localDb.getSetting("public_url_override") }.getOrNull() }
        if (!publicOverride.isNullOrBlank()) {
            val pubUrl = runCatching { URL(publicOverride) }.getOrNull()
            if (pubUrl != null && pubUrl.protocol.equals(url.protocol, ignoreCase = true) &&
                pubUrl.host.orEmpty().removePrefix("[").removeSuffix("]").equals(host, ignoreCase = true) &&
                effectivePort(pubUrl) == effectivePort(url)
            ) {
                return true
            }
        }
        return false
    }

    private fun effectivePort(url: URL): Int = if (url.port != -1) url.port else url.defaultPort

    private fun applyCors(session: IHTTPSession, response: Response): Response {
        val origin = session.headers["origin"]
        if (!origin.isNullOrBlank() && isAllowedOrigin(origin)) {
            response.addHeader("Access-Control-Allow-Origin", origin)
            response.addHeader("Access-Control-Allow-Credentials", "true")
            response.addHeader("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS")
            response.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
            response.addHeader("Vary", "Origin")
        }
        return response
    }

    /** Clients' reply coroutines still running ([SwonalWsClient.replies]): one ends once its client is closed. */
    private val activeReplyWriters = java.util.concurrent.atomic.AtomicInteger()

    /** Unit tests only: [activeReplyWriters]. */
    internal val activeReplyWritersForTest: Int get() = activeReplyWriters.get()

    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
        // Recheck at construction in case credentials changed after serve approved the upgrade.
        val generation = repo.localEngine.authSessionGeneration
        val auth = runBlocking { checkRequestAuth(handshake) }
        val sessionId = extractSessionCookie(handshake).takeIf { auth.hasValidSessionCookie }
        return SwonalWsClient(handshake, generation, auth.authenticated, sessionId, checkNotNull(clientTransport.get()))
    }

    private inner class SwonalWsClient(
        handshake: IHTTPSession,
        private val generation: Long,
        private val authenticated: Boolean,
        private val sessionId: String?,
        private val socket: Socket
    ) : WebSocket(handshake) {
        private fun abortTransport() {
            // Closing the raw TCP socket unblocks both reads and writes, even on old TLS providers.
            runCatching {
                val tls = tlsServerSocket
                if (tls != null) tls.abort(socket) else socket.close()
            }
        }

        private fun checkSocketAuth(): Boolean {
            val cookie = sessionId?.let { authSessions[it] }
            val valid = authenticated && generation == repo.localEngine.authSessionGeneration &&
                (sessionId == null || (cookie != null && cookie.generation == generation &&
                    cookie.expiresAt > System.currentTimeMillis()))
            if (!valid) {
                // Close the transport directly so a stalled send cannot block revocation.
                // NanoWSD's reader invokes onClose, including the disconnect safety handling.
                abortTransport()
            }
            return valid
        }

        override fun send(payload: String) {
            if (!checkSocketAuth()) throw IOException("WebSocket authentication expired")
            super.send(payload)
        }

        /**
         * This client's own replies that the repository makes under its locks (step_load_status), sent
         * in order from one coroutine: queueing never blocks, and a slow phone never holds a lock. Bounded: a
         * client this far behind isn't reading, and is closed ([reply]) rather than let the queue grow.
         */
        private val replies = Channel<String>(REPLY_BACKLOG_MAX)

        init {
            activeReplyWriters.incrementAndGet()
            scope.launch {
                try {
                    for (text in replies) runCatching { send(text) }
                } finally {
                    activeReplyWriters.decrementAndGet()
                }
            }
        }

        override fun onOpen() {
            if (!checkSocketAuth()) return
            sockets.add(this)
            val ui = repo.uiStateFlow.value
            val frame = repo.latestTelemetryFrame()
            runCatching {
                send(
                    SwonalJson.encodeToString(
                        buildJsonObject {
                            put("type", "daemon_status")
                            put("connected", ui.daemonConnected)
                            // The kiosk holds a Companion's step loads (step_load); server-app doesn't.
                            put("stepLoads", true)
                        }
                    )
                )
                send(
                    SwonalJson.encodeToString(
                        buildJsonObject {
                            put("type", "session_state")
                            put(
                                "state",
                                SwonalJson.encodeToJsonElement(
                                    com.swonal.kiosk.model.SharedSessionState.serializer(),
                                    ui.sessionState
                                )
                            )
                            repo.currentKioskMuted()?.let { put("kioskMuted", it) }
                        }
                    )
                )
                repo.currentKioskMuted()?.let { muted ->
                    send(
                        SwonalJson.encodeToString(
                            buildJsonObject {
                                put("type", "audio_state")
                                put("kioskMuted", muted)
                                put("silentHold", repo.kioskAudioController?.isSilentHold() == true)
                            }
                        )
                    )
                }
                send(
                    SwonalJson.encodeToString(
                        buildJsonObject {
                            put("type", "telemetry")
                            put("mode", frame.mode)
                            put("weight_enabled", frame.weightEnabled)
                            put("target_weight_lb", frame.targetWeightLb)
                            put("applied_resistance_lb", frame.appliedResistanceLb)
                            put("profile_mode", frame.profileMode)
                            put("modifier_pct", frame.modifierPct)
                            put("rep_count", frame.repCount)
                            put("accessory", frame.accessory)
                            put("left_cable", SwonalJson.encodeToJsonElement(com.swonal.kiosk.model.CableData.serializer(), frame.leftCable))
                            put("right_cable", SwonalJson.encodeToJsonElement(com.swonal.kiosk.model.CableData.serializer(), frame.rightCable))
                            put("arm_positions", SwonalJson.encodeToJsonElement(com.swonal.kiosk.model.ArmPositions.serializer(), frame.armPositions))
                            put("link_lost", frame.linkLost)
                            frame.motorState?.let { put("motor_state", it) }
                            put("start_point_moved", frame.startPointMoved)
                            // Replayed on connect, not just sent by the daemon (see TelemetryFrame.snapshot).
                            put("snapshot", true)
                        }
                    )
                )
            }
        }

        override fun onClose(
            code: WebSocketFrame.CloseCode?,
            reason: String?,
            initiatedByRemote: Boolean
        ) {
            sockets.remove(this)
            replies.close()
            // Crucial Safety Boundary: never turn off Kiosk resistance when a phone Companion disconnects
            // while the Kiosk screen/UI heartbeat is actively running!
            if (sockets.isEmpty() && !repo.isUiAliveForWatchdog() && repo.isWeightCurrentlyEngaged()) {
                repo.disableWeight()
            }
        }

        override fun onMessage(message: WebSocketFrame?) {
            val rawText = message?.textPayload ?: return
            val obj = runCatching { SwonalJson.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return
            val type = obj["type"]?.jsonPrimitive?.contentOrNull
            // Emergency WEIGHT OFF remains permitted even if the session was just revoked.
            if (type == "disable_weight") {
                IdleActivityTracker.noteActivity()
                repo.disableWeight()
                checkSocketAuth()
                return
            }
            if (!checkSocketAuth()) return
            // Companion commands count as activity for the screen sleep timeout; keep-alive pings don't.
            if (type != null && type != "ping") IdleActivityTracker.noteActivity()
            when (type) {
                "ping" -> runCatching { send("""{"type":"pong"}""") }
                "set_weight" -> {
                    val w = obj["weight_lb"]?.jsonPrimitive?.doubleOrNull ?: return
                    // Refuse (like server-app and the daemon) rather than set a weight the
                    // companion didn't ask for; the range is the daemon's once it reports one.
                    val rangeError = if (w.isFinite()) repo.uiStateFlow.value.weightLimits.remoteWeightError(w) else "Invalid weight_lb"
                    if (rangeError != null) {
                        runCatching {
                            send(SwonalJson.encodeToString(buildJsonObject {
                                put("type", "error")
                                put("message", rangeError)
                            }))
                        }
                        return
                    }
                    val rawProfile = obj["profile"]?.jsonPrimitive?.contentOrNull?.trim()
                    // Validate in upper case, then send lower case: the daemon only accepts lower-case profiles.
                    val profile = rawProfile?.uppercase(Locale.US)?.takeIf { it in VALID_WEIGHT_PROFILES }
                        ?.lowercase(Locale.US)
                    if (rawProfile != null && profile == null) {
                        runCatching { send("""{"type":"error","message":"Invalid weight profile"}""") }
                        return
                    }
                    // Checked here too with no profile (the repository then sends the mode the kiosk shows),
                    // so the reply says why. A locked kiosk is refused as locked by setWeight.
                    if (experimentalModeRefused(profile)) return sendExperimentalModesOff("set_weight")
                    val mod = obj["modifier_pct"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 100)
                    if (repo.setWeight(w, profile, mod, allowWhileEngaged = false, byLifter = true) == MotorSend.REFUSED) {
                        // Experimental modes turned off since the check above are why the repository refused it, if so.
                        if (experimentalModeRefused(profile)) sendExperimentalModesOff("set_weight") else sendRefusal("set_weight")
                    }
                }
                "enable_weight" -> {
                    if (repo.isUiAliveForWatchdog() && repo.uiStateFlow.value.safetyEvent == null) {
                        repo.setWeightEnabled(true)
                    }
                }
                "toggle_weight" -> {
                    if (repo.isWeightCurrentlyEngaged()) {
                        repo.disableWeight()
                    } else if (repo.isUiAliveForWatchdog() && repo.uiStateFlow.value.safetyEvent == null) {
                        repo.setWeightEnabled(true)
                    }
                }
                // A name the daemon would reject is ignored, not declared and kept as the lifter's pick.
                // Every attachment change from a /ws client is taken as if sent with require_disengaged,
                // flag or not: refused while the weight may be on, and never turning the weight off. A
                // remote client never cuts the weight for a switch; only the kiosk's own pick does.
                "set_accessory" -> AccessoryCatalog.normalizeOrNull(obj["accessory"]?.jsonPrimitive?.contentOrNull)
                    ?.let { accessory ->
                        if (repo.setAccessoryUnlessLoaded(accessory) == MotorSend.REFUSED) sendRefusal("set_accessory")
                    }
                "step_load" -> handleStepLoad(obj)
                "reset_reps" -> repo.resetReps()
                "set_active_user" -> obj["userId"]?.jsonPrimitive?.contentOrNull?.let { repo.switchUser(it) }
                "set_partner_mode" -> {
                    val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
                    val ids = (obj["partnerUserIds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    val expected = obj["expectedActiveUserId"]?.jsonPrimitive?.contentOrNull
                    if (repo.uiStateFlow.value.authRequired) return
                    if (!enabled) {
                        repo.setPartnerMode(false)
                    } else if (expected != null) {
                        if (ids?.size == 2 && ids.first() == expected) {
                            repo.setPartnerMode(true, ids[1], expected)
                        }
                    } else {
                        if (repo.isWeightCurrentlyEngaged()) return
                        repo.localEngine.setPartnerMode(true, ids)
                    }
                }
                "skip_rest_timer" -> repo.skipRestTimer()
                "start_rest_timer" -> {
                    val cur = repo.uiStateFlow.value.restSecondsRemaining
                    val sec = (obj["seconds"]?.jsonPrimitive?.intOrNull ?: 60).coerceIn(1, 3600)
                    repo.addRestSeconds((sec - cur).let { if (cur == 0) sec else it })
                }
                "clear_queued_workout" -> repo.localEngine.clearQueuedWorkout()
                "music_updated" -> broadcastRawWsFrame(rawText)
            }
        }

        /**
         * A step_load: the next step's attachment and weight from a Companion that only asks. Checked
         * here (a usable id; a known attachment; a weight in range, as a set_weight's); then the
         * repository drops it (another lifter's), refuses it (a locked kiosk, no motor link, or an
         * experimental mode while they are off), sends it now or owes it until the weight is off
         * ([SwonalRepository.applyRemoteStepLoad]). This client alone hears back, with step_load_status.
         * An AUTO step's weight is the lifter's, as the kiosk's own Next loads it, or nothing is sent
         * ([SwonalRepository.applyRemoteAutoStepLoad]).
         */
        private fun handleStepLoad(obj: JsonObject) {
            val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.isNotEmpty() && it.length <= StepLoadStatus.ID_MAX }
            // Refused, but newer than the step load before it, which is dropped (see refuseRemoteStepLoad).
            fun invalid(message: String) = repo.refuseRemoteStepLoad(
                StepLoadStatus(id, StepLoadStatus.REFUSED, StepLoadStatus.REASON_INVALID, message), ::reply
            )
            // Fixed text, never the client's value: a refusal is queued for a client that may not read it
            // (REPLY_BACKLOG_MAX bounds the count of replies, so each must be small).
            if (id == null) return invalid("Invalid step load id")
            val rawAccessory = obj["accessory"]?.takeIf { it !is JsonNull }
            val accessory = rawAccessory?.let { raw ->
                AccessoryCatalog.normalizeOrNull((raw as? JsonPrimitive)?.contentOrNull)
                    ?: return invalid("Invalid accessory")
            }
            val hasWeight = listOf("weight_lb", "profile", "modifier_pct").any { obj[it] != null && obj[it] !is JsonNull }
            var weightLb: Double? = null
            var profile: String? = null
            var mod: Int? = null
            if (hasWeight) {
                val w = (obj["weight_lb"] as? JsonPrimitive)?.doubleOrNull
                // Invalid only outside the web client's own range: within it but past the daemon's configured
                // range, capped to that range, as the kiosk's own step loads are, so the step's attachment still goes.
                val rangeError = when {
                    w == null || !w.isFinite() -> "Invalid weight_lb"
                    else -> WeightLimits().remoteWeightError(w)
                }
                if (rangeError != null) return invalid(rangeError)
                // Given but not a string: refused, never taken as the current profile.
                obj["profile"]?.takeIf { it !is JsonNull }?.let { raw ->
                    if ((raw as? JsonPrimitive)?.isString != true) return invalid("Invalid weight profile")
                }
                val rawProfile = (obj["profile"] as? JsonPrimitive)?.contentOrNull?.trim()
                // As set_weight: validated in upper case, sent lower case.
                profile = rawProfile?.uppercase(Locale.US)?.takeIf { it in VALID_WEIGHT_PROFILES }?.lowercase(Locale.US)
                if (rawProfile != null && profile == null) return invalid("Invalid weight profile")
                // Given but not a whole number: refused, never taken as the current modifier.
                mod = obj["modifier_pct"]?.takeIf { it !is JsonNull }?.let { raw ->
                    ((raw as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return invalid("Invalid modifier_pct"))
                        .coerceIn(0, 100)
                }
                // Within what a step can hold (5-200 lb), not the motor's range: the repository caps it there and
                // keeps the weight asked, so the lifter is told when it goes out lower.
                weightLb = WeightLimits.DEFAULT.clamp(w!!)
            }
            // An AUTO routine step's weight ("auto": JSON true; anything else is no AUTO step, as before): weight_lb
            // is then the step's own weight (what Auto-Adjust OFF loads, and what a kiosk without this field loads),
            // and the step's exercise and rep goal pick the lifter's AUTO weight. Malformed fields are refused.
            var autoStep: SwonalRepository.RemoteAutoStep? = null
            if (weightLb != null && (obj["auto"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true) {
                // Any exercise id, as the kiosk's own Next takes a routine step's (one deleted since the workout
                // started included): with Auto-Adjust OFF it isn't used, and with it ON it picks the weight as there.
                val exerciseId = (obj["exerciseId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.takeIf { it.isNotEmpty() } ?: return invalid("Invalid exerciseId")
                // Any whole-number rep goal, as the kiosk's own Next takes a routine's stored one: with Auto-Adjust
                // OFF it isn't used, and with it ON it picks the remembered weight and the first-time weight as there.
                val targetReps = (obj["targetReps"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                    ?: return invalid("Invalid targetReps")
                val pct = obj["programLoadPct"]?.let { value ->
                    (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it in 1.0..100.0 }
                        ?: return invalid("Invalid programLoadPct")
                }
                autoStep = SwonalRepository.RemoteAutoStep(exerciseId, targetReps, pct)
            }
            if (accessory == null && weightLb == null) return invalid("A step load needs an accessory or a weight_lb")
            // Given but not a lifter id: refused, never taken as the lifter active now.
            val userId = obj["userId"]?.takeIf { it !is JsonNull }?.let { raw ->
                (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                    ?: return invalid("Invalid userId")
            }
            // Older clients send no session id. An explicit binding may never degrade to an unbound load.
            val sessionId = obj["sessionId"]?.let { raw ->
                (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                    ?: return invalid("Invalid sessionId")
            }
            // An attachment restoration after Finish must never apply over a new session.
            val requireNoSession = obj["requireNoSession"]?.let { raw ->
                if (raw != JsonPrimitive(true) || sessionId != null || hasWeight || accessory == null || userId == null) {
                    return invalid("Invalid Free Lift restoration")
                }
                true
            } ?: false
            if (autoStep != null && weightLb != null) {
                // An AUTO weight is a lifter's own: without the lifter it can't be worked out, and the step's own
                // weight would be a placeholder, so nothing is sent.
                if (userId == null) return invalid("An AUTO step load needs its userId")
                return repo.applyRemoteAutoStepLoad(id, accessory, autoStep, weightLb, profile, mod, userId, sessionId, ::reply)
            }
            repo.applyRemoteStepLoad(id, accessory, weightLb, profile, mod, userId, sessionId, requireNoSession, reply = ::reply)
        }

        /** Queues [status] for this client alone (see [replies]); safe under the repository's locks. */
        private fun reply(status: StepLoadStatus) {
            val text = SwonalJson.encodeToString(buildJsonObject {
                put("type", "step_load_status")
                put("id", status.id)
                put("state", status.state)
                status.reason?.let { put("reason", it) }
                put("message", status.message)
            })
            // Full: the client has stopped reading. Its connection ends (off the repository's locks) rather than
            // drop a status silently; it reconnects, and reads the motor's state from telemetry.
            if (replies.trySend(text).isFailure && !replies.isClosedForSend) {
                replies.close()
                sockets.remove(this)
                scope.launch {
                    // A graceful close can wait for a stalled sendFrame. Abort the underlying
                    // socket so the failed reader invokes the usual onClose cleanup.
                    abortTransport()
                }
            }
        }

        /**
         * [command] wasn't sent ([MotorSend.REFUSED]): the kiosk is locked (code LOCKED), or the
         * weight may be on (code ENGAGED, as the daemon's own refusal). Only this client is told.
         */
        private fun sendRefusal(command: String) {
            if (repo.uiStateFlow.value.authRequired) sendError(command, REFUSED_LOCKED, "Kiosk is locked")
            else sendError(command, LOAD_REFUSED_ENGAGED, "Refused: weight is engaged")
        }

        /**
         * Whether a weight in [profile] is refused because its mode is experimental and experimental
         * modes are off, on a kiosk that isn't locked (a locked one is refused as locked). With no
         * [profile], the mode the kiosk shows ([SwonalRepository.telemetryFlow]), which setWeight then
         * sends: the motor can still be on an experimental mode after they are turned off, until its
         * next Weight On. Checked before engaged: turning the weight off wouldn't let it go out.
         */
        private fun experimentalModeRefused(profile: String?): Boolean =
            !repo.uiStateFlow.value.authRequired &&
                Units.isExperimentalMode(profile ?: repo.telemetryFlow.value.profileMode) &&
                !repo.prefs.experimentalModesEnabled

        /**
         * [command] refused because its mode is experimental and experimental modes are off. No code:
         * it isn't a motor refusal, and nothing the lifter does on the motor makes it go out.
         */
        private fun sendExperimentalModesOff(command: String) = sendError(command, null, EXPERIMENTAL_MODES_OFF)

        private fun sendError(command: String, code: String?, message: String) {
            runCatching {
                send(SwonalJson.encodeToString(buildJsonObject {
                    put("type", "error")
                    put("command", command)
                    code?.let { put("code", it) }
                    put("message", message)
                }))
            }
        }

        override fun onPong(pong: WebSocketFrame?) = Unit

        override fun onException(exception: IOException?) {
            sockets.remove(this)
            replies.close()
        }
    }

    companion object {
        /** Unread step_load_status replies one client may have queued before it is closed. */
        const val REPLY_BACKLOG_MAX = 64
        const val DEFAULT_JSON_MAX_BYTES = 2L * 1024 * 1024
        const val RESTORE_JSON_MAX_BYTES = 10L * 1024 * 1024
        const val SESSION_TTL_MS = 30L * 24 * 60 * 60 * 1000L
        const val COOKIE_NAME = "swonal_session"

        /** Error code of a /ws command refused because the kiosk is locked. */
        const val REFUSED_LOCKED = "LOCKED"

        /**
         * A /ws set_weight refused because its mode (the one it names, or with none the kiosk's) is
         * experimental and experimental modes are off.
         */
        const val EXPERIMENTAL_MODES_OFF =
            "Experimental resistance modes are off on the kiosk: pick another mode, or turn them on under Settings > Admin & System"

        /**
         * The weight profiles a client may name, in upper case (the daemon takes them in lower case), the
         * combined modes ([ModeCombos.COMPOSITE_MODES]) included.
         */
        internal val VALID_WEIGHT_PROFILES: Set<String> = setOf(
            "STANDARD",
            "ECCENTRIC",
            "CHAINS",
            "SPOTTER",
            "BURNOUT",
            "SMART_FLEX",
            "BELL_ECCENTRIC",
            "REVERSE_CHAINS_ECCENTRIC",
            "CHAINS_ECCENTRIC",
            "QUADRATIC_ECCENTRIC",
            "PERTURBATION",
            "REVERSE_CHAINS",
            "ECCENTRIC_REDUCTION"
        ) + ModeCombos.COMPOSITE_MODES.map { it.uppercase(Locale.US) }

        private val SAFE_SINGLE_FILE = Regex("^[A-Za-z0-9._-]+$")
        private val LAN_V4_10 = Regex("^10\\.\\d+\\.\\d+\\.\\d+$")
        private val LAN_V4_192 = Regex("^192\\.168\\.\\d+\\.\\d+$")
        private val LAN_V4_172 = Regex("^172\\.(1[6-9]|2\\d|3[0-1])\\.\\d+\\.\\d+$")

        fun discoverLanIpv4s(): List<String> {
            val ranked = mutableListOf<Pair<Int, String>>()
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    val priority = when {
                        iface.name.startsWith("wlan") -> 0
                        iface.name.startsWith("eth") -> 1
                        iface.name.startsWith("en") -> 2
                        else -> 3
                    }
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            val host = addr.hostAddress ?: continue
                            if (addr.isSiteLocalAddress || host.startsWith("10.") || host.startsWith("192.168.")) {
                                ranked += priority to host
                            }
                        }
                    }
                }
            }
            return ranked.sortedBy { it.first }.map { it.second }.distinct()
        }

        fun guessMimeType(path: String): String {
            val lower = path.lowercase(Locale.US)
            return when {
                lower.endsWith(".html") -> "text/html; charset=utf-8"
                lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript; charset=utf-8"
                lower.endsWith(".wasm") -> "application/wasm"
                lower.endsWith(".css") -> "text/css; charset=utf-8"
                lower.endsWith(".svg") -> "image/svg+xml"
                lower.endsWith(".png") -> "image/png"
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
                lower.endsWith(".webp") -> "image/webp"
                lower.endsWith(".gif") -> "image/gif"
                lower.endsWith(".json") || lower.endsWith(".map") -> "application/json; charset=utf-8"
                lower.endsWith(".woff2") -> "font/woff2"
                lower.endsWith(".woff") -> "font/woff"
                lower.endsWith(".ttf") -> "font/ttf"
                lower.endsWith(".ico") -> "image/x-icon"
                else -> "application/octet-stream"
            }
        }
    }
}
