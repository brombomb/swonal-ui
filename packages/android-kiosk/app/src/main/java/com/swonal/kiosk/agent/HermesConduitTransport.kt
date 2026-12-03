package com.swonal.kiosk.agent

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Conduit-style client for Nous Research Hermes Agent Gateway:
 * - Connects over WebSocket (`/api/ws`, `Sec-WebSocket-Protocol: hermes-gateway-v1`)
 * - Waits for `gateway.ready`, sends `client.capabilities`, submits `prompt.submit`,
 *   streams `message.delta` / `tool.start` / `tool.complete` / `message.complete`,
 *   and supports `prompt.cancel` for voice barge-in.
 * - Synthesizes speech via `POST /v1/audio/speech` (`response_format: "mp3"`), returning
 *   `null` when unavailable so the call screen falls back smoothly to Android TTS.
 */
class HermesConduitTransport(
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null
) : AgentCallTransport {

    override val backend: AgentBackendType = AgentBackendType.HERMES

    private val _events = MutableSharedFlow<AgentCallEvent>(extraBufferCapacity = 128)
    override val events: SharedFlow<AgentCallEvent> = _events.asSharedFlow()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val seq = AtomicInteger(1)

    private val client: OkHttpClient = httpClientOverride ?: OkHttpClient.Builder().apply {
        connectTimeout(6, TimeUnit.SECONDS)
        readTimeout(0, TimeUnit.SECONDS) // Long-lived WebSocket
        writeTimeout(10, TimeUnit.SECONDS)
        pingInterval(20, TimeUnit.SECONDS)
        dns(UrlSecurity.createSafeDns(allowLoopback = false))
        followRedirects(false)
        followSslRedirects(false)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()

    private val restClient: OkHttpClient = httpClientOverride ?: client.newBuilder()
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.SECONDS)
        .build()

    private val socketLock = Any()
    private var activeSocket: WebSocket? = null

    @Volatile
    private var activeConfig: ResolvedAgentCallConfig? = null

    @Volatile
    private var currentTurnId: String? = null

    @Volatile
    private var sessionCookieHeader: String? = null

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var pendingSessionRpcId: String? = null

    @Volatile
    private var resumeAttemptedFallback: Boolean = false

    private fun authenticateBasicIfNeeded(config: ResolvedAgentCallConfig): Pair<String?, String?> {
        val creds = HermesRpcCodec.parseBasicCredentials(config.hermesToken) ?: return null to null
        val (username, password) = creds
        val loginPayload = SwonalJson.encodeToString(
            buildJsonObject {
                put("provider", "basic")
                put("username", username)
                put("password", password)
            }
        )
        val loginReq = Request.Builder()
            .url("${config.hermesBaseUrl}/auth/password-login")
            .post(loginPayload.toRequestBody(jsonMediaType))
            .build()
        val cookieHeader = restClient.newCall(loginReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Hermes login failed (HTTP ${resp.code}): ${raw.take(120)}")
            }
            val cookies = resp.headers("Set-Cookie")
                .mapNotNull { it.substringBefore(';').trim().takeIf { nv -> nv.contains('=') } }
            if (cookies.isEmpty()) {
                throw IllegalStateException("Hermes login succeeded without a session cookie")
            }
            cookies.joinToString("; ")
        }
        sessionCookieHeader = cookieHeader

        val ticketReq = Request.Builder()
            .url("${config.hermesBaseUrl}/api/auth/ws-ticket")
            .header("Cookie", cookieHeader)
            .post("{}".toRequestBody(jsonMediaType))
            .build()
        val ticket = restClient.newCall(ticketReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Hermes ws-ticket failed (HTTP ${resp.code}): ${raw.take(120)}")
            }
            val obj = runCatching { SwonalJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            obj?.get("ticket")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Hermes ws-ticket response missing ticket")
        }
        return cookieHeader to ticket
    }

    override suspend fun connect(config: ResolvedAgentCallConfig) {
        if (config.hermesBaseUrl.isBlank()) {
            _events.tryEmit(AgentCallEvent.Error("Hermes Gateway URL is not configured", recoverable = false))
            return
        }
        disconnect()
        activeConfig = config
        _events.tryEmit(AgentCallEvent.Connecting)

        val (cookieHeader, ticket) = runCatching {
            withContext(Dispatchers.IO) { authenticateBasicIfNeeded(config) }
        }.getOrElse { err ->
            _events.tryEmit(AgentCallEvent.Error(err.message ?: "Hermes authentication failed", recoverable = false))
            return
        }

        val wsUrl = if (!ticket.isNullOrBlank()) {
            HermesRpcCodec.buildWsUrlWithTicket(config.hermesBaseUrl, ticket)
        } else {
            HermesRpcCodec.buildWsUrl(config.hermesBaseUrl)
        }
        val reqBuilder = Request.Builder().url(wsUrl)
        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        } else if (config.hermesToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.hermesToken}")
        }

        val readyDeferred = CompletableDeferred<Boolean>()
        val sessionReadyDeferred = CompletableDeferred<String?>()
        activeSessionId = null
        pendingSessionRpcId = null
        resumeAttemptedFallback = false

        val ws = synchronized(socketLock) {
            client.newWebSocket(
                reqBuilder.build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val isCurrent = synchronized(socketLock) { activeSocket === webSocket }
                        if (!isCurrent) return
                        val pendingId = pendingSessionRpcId
                        val resolvedSid = HermesRpcCodec.extractSessionIdFromResult(text, pendingId)
                        if (resolvedSid != null) {
                            activeSessionId = resolvedSid
                            pendingSessionRpcId = null
                            if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(resolvedSid)
                            return
                        }
                        if (HermesRpcCodec.isRpcErrorForId(text, pendingId)) {
                            if (!resumeAttemptedFallback) {
                                resumeAttemptedFallback = true
                                val createId = "sess-${seq.getAndIncrement()}"
                                pendingSessionRpcId = createId
                                webSocket.send(HermesRpcCodec.buildSessionCreateRequest(createId))
                                return
                            }
                            pendingSessionRpcId = null
                            if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(null)
                        }

                        val event = HermesRpcCodec.parseIncomingFrame(text, currentTurnId) ?: return
                        if (event is AgentCallEvent.Connected) {
                            val capId = "init-${seq.getAndIncrement()}"
                            webSocket.send(HermesRpcCodec.buildCapabilitiesRequest(capId))
                            val sessId = "sess-${seq.getAndIncrement()}"
                            pendingSessionRpcId = sessId
                            val requestedSid = config.hermesSessionId.trim()
                            if (requestedSid.isEmpty() || requestedSid.equals("current", ignoreCase = true)) {
                                resumeAttemptedFallback = true
                                webSocket.send(HermesRpcCodec.buildSessionCreateRequest(sessId))
                            } else {
                                webSocket.send(HermesRpcCodec.buildSessionResumeRequest(sessId, requestedSid))
                            }
                            if (!readyDeferred.isCompleted) readyDeferred.complete(true)
                        }
                        if (event is AgentCallEvent.TurnCompleted) {
                            currentTurnId = null
                        }
                        _events.tryEmit(event)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val wasCurrent = synchronized(socketLock) {
                            val match = activeSocket === webSocket
                            if (match) activeSocket = null
                            match
                        }
                        if (!wasCurrent) return
                        val codeHint = response?.code?.let { " (HTTP $it)" }.orEmpty()
                        val msg = "Hermes connection failed$codeHint: ${t.message ?: t.javaClass.simpleName}"
                        if (!readyDeferred.isCompleted) readyDeferred.complete(false)
                        if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(null)
                        _events.tryEmit(AgentCallEvent.Error(msg, recoverable = false))
                        _events.tryEmit(AgentCallEvent.Disconnected(msg))
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        val wasCurrent = synchronized(socketLock) {
                            val match = activeSocket === webSocket
                            if (match) activeSocket = null
                            match
                        }
                        if (!wasCurrent) return
                        if (!readyDeferred.isCompleted) readyDeferred.complete(false)
                        if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(null)
                        _events.tryEmit(AgentCallEvent.Disconnected(reason.takeIf { it.isNotBlank() }))
                    }
                }
            ).also { activeSocket = it }
        }

        val ok = withTimeoutOrNull(8_000L) { readyDeferred.await() } ?: false
        if (!ok && synchronized(socketLock) { activeSocket === ws }) {
            _events.tryEmit(AgentCallEvent.Error("Timed out waiting for Hermes gateway.ready", recoverable = false))
            return
        }
        withTimeoutOrNull(4_000L) { sessionReadyDeferred.await() }
    }

    override suspend fun sendUserText(text: String, workoutContext: String?): String {
        val ws = synchronized(socketLock) { activeSocket }
            ?: throw IllegalStateException("Not connected to Hermes Gateway")
        val cfg = activeConfig ?: throw IllegalStateException("Missing Hermes configuration")
        val sid = activeSessionId ?: cfg.hermesSessionId
        val turnId = "turn-${seq.getAndIncrement()}"
        currentTurnId = turnId
        val fullPrompt = if (!workoutContext.isNullOrBlank()) {
            "[Live Tonal Workout Context: $workoutContext]\n\n$text"
        } else {
            text
        }
        val frame = HermesRpcCodec.buildPromptSubmitRequest(
            id = turnId,
            sessionId = sid,
            text = fullPrompt
        )
        val sent = ws.send(frame)
        if (!sent) {
            currentTurnId = null
            throw IllegalStateException("Failed to transmit message over Hermes WebSocket")
        }
        _events.tryEmit(AgentCallEvent.TurnStarted(turnId))
        return turnId
    }

    override suspend fun cancelActiveTurn() {
        val ws = synchronized(socketLock) { activeSocket } ?: return
        val cfg = activeConfig ?: return
        currentTurnId = null
        val sid = activeSessionId ?: cfg.hermesSessionId
        val frame = HermesRpcCodec.buildSessionInterruptRequest(
            id = "cancel-${seq.getAndIncrement()}",
            sessionId = sid
        )
        ws.send(frame)
    }

    override suspend fun synthesizeSpeech(text: String): ByteArray? = withContext(Dispatchers.IO) {
        val cfg = activeConfig ?: return@withContext null
        if (cfg.ttsMode == StoredAgentCallConfig.TTS_MODE_DEVICE_TTS) return@withContext null
        val cleaned = text.trim()
        if (cleaned.isEmpty() || cfg.hermesBaseUrl.isBlank()) return@withContext null

        val cookie = sessionCookieHeader

        // 1. Hermes dashboard native TTS route (`POST /api/audio/speak` -> base64 data_url)
        val speakBytes = runCatching {
            val payload = SwonalJson.encodeToString(buildJsonObject { put("text", cleaned) })
            val reqBuilder = Request.Builder()
                .url("${cfg.hermesBaseUrl}/api/audio/speak")
                .post(payload.toRequestBody(jsonMediaType))
            if (!cookie.isNullOrBlank()) {
                reqBuilder.header("Cookie", cookie)
            } else if (cfg.hermesToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${cfg.hermesToken}")
            }
            restClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                val obj = SwonalJson.parseToJsonElement(raw).jsonObject
                HermesRpcCodec.decodeAudioDataUrl(obj["data_url"]?.jsonPrimitive?.contentOrNull)
            }
        }.getOrNull()
        if (speakBytes != null) return@withContext speakBytes

        // 2. OpenAI-compatible audio speech fallback (`POST /v1/audio/speech`)
        runCatching {
            val payload = SwonalJson.encodeToString(
                buildJsonObject {
                    put("input", cleaned)
                    put("response_format", "mp3")
                }
            )
            val reqBuilder = Request.Builder()
                .url("${cfg.hermesBaseUrl}/v1/audio/speech")
                .post(payload.toRequestBody(jsonMediaType))
            if (!cookie.isNullOrBlank()) {
                reqBuilder.header("Cookie", cookie)
            } else if (cfg.hermesToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${cfg.hermesToken}")
            }
            restClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.bytes()?.takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }

    override suspend fun testConnection(config: ResolvedAgentCallConfig): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (config.hermesBaseUrl.isBlank()) {
                return@withContext false to "Enter your Hermes Gateway URL first."
            }
            val (cookieHeader, ticket) = runCatching {
                authenticateBasicIfNeeded(config)
            }.getOrElse { err ->
                return@withContext false to (err.message ?: "Hermes authentication failed")
            }

            val wsUrl = if (!ticket.isNullOrBlank()) {
                HermesRpcCodec.buildWsUrlWithTicket(config.hermesBaseUrl, ticket)
            } else {
                HermesRpcCodec.buildWsUrl(config.hermesBaseUrl)
            }
            val reqBuilder = Request.Builder().url(wsUrl)
            if (!cookieHeader.isNullOrBlank()) {
                reqBuilder.header("Cookie", cookieHeader)
            } else if (config.hermesToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${config.hermesToken}")
            }

            val resultDeferred = CompletableDeferred<Pair<Boolean, String>>()
            val probeWs = client.newWebSocket(
                reqBuilder.build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val ev = HermesRpcCodec.parseIncomingFrame(text, null)
                        if (ev is AgentCallEvent.Connected) {
                            val ver = ev.serverVersion?.let { " (v$it)" }.orEmpty()
                            if (!resultDeferred.isCompleted) {
                                resultDeferred.complete(true to "Connected to Hermes Gateway$ver")
                            }
                            webSocket.close(1000, "test-ok")
                        } else if (ev is AgentCallEvent.Error && !resultDeferred.isCompleted) {
                            resultDeferred.complete(false to ev.message)
                            webSocket.close(1000, "test-err")
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (!resultDeferred.isCompleted) {
                            val code = response?.code?.let { "HTTP $it — " }.orEmpty()
                            resultDeferred.complete(false to "$code${t.message ?: t.javaClass.simpleName}")
                        }
                    }
                }
            )

            val wsResult = withTimeoutOrNull(5_000L) { resultDeferred.await() }
            runCatching { probeWs.close(1000, null) }
            if (wsResult != null && wsResult.first) {
                return@withContext wsResult
            }

            // Fallback probe for voice-config REST route in case WS path differs
            val restProbe = runCatching {
                val rBuilder = Request.Builder()
                    .url("${config.hermesBaseUrl}/api/audio/voice-config")
                    .get()
                if (!cookieHeader.isNullOrBlank()) {
                    rBuilder.header("Cookie", cookieHeader)
                } else if (config.hermesToken.isNotBlank()) {
                    rBuilder.header("Authorization", "Bearer ${config.hermesToken}")
                }
                restClient.newCall(rBuilder.build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        true to "Hermes HTTP reachable (voice-config HTTP ${resp.code}), but /api/ws handshake did not emit gateway.ready"
                    } else {
                        false to (wsResult?.second ?: "HTTP ${resp.code} from Hermes Gateway")
                    }
                }
            }.getOrNull()

            restProbe ?: (wsResult ?: (false to "Timed out reaching Hermes Gateway"))
        }

    override suspend fun disconnect() {
        val prev = synchronized(socketLock) {
            val old = activeSocket
            activeSocket = null
            old
        }
        currentTurnId = null
        activeSessionId = null
        pendingSessionRpcId = null
        sessionCookieHeader = null
        runCatching { prev?.close(1000, "hangup") }
    }
}
