package com.swonal.kiosk.net

import com.swonal.kiosk.model.CalibrationStatus
import com.swonal.kiosk.model.DaemonHealth
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.HandleEvent
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
import com.swonal.kiosk.model.SafetyEvent
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.model.WsMessageParser
import com.swonal.kiosk.util.DeepSleepCoordinator
import com.swonal.kiosk.util.DeepSleepPolicy
import com.swonal.kiosk.util.TelemetryFrameCounter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Outcome of asking the local daemon to switch back to Custom mode (`/api/mode/custom`). */
enum class CustomSwitchResult {
    SUCCESS,
    REFUSED,
    TIMEOUT,
    UNREACHABLE,
}

/** A local telemetry [frame] paired with its socket receipt time on [System.nanoTime]. */
internal data class LocalTelemetryFrame(val frame: TelemetryFrame, val receivedNanoTime: Long)

/** The daemon's `/ws` command that holds Smart Handle / Bar button engages ([LocalDaemonFailSafeClient.setButtonEngageHold]). */
private const val HOLD_BUTTON_ENGAGE = "hold_button_engage"
private const val OFF_TONAL_STEP = "off_tonal_step"

/**
 * Phase 3 — Local Fail-Safe Fast Path (`tonal-daemon` Direct Control on http://127.0.0.1:8765).
 *
 * Hardened for physical motor safety:
 * - Loopback-only target URL enforcement
 * - 2s WebSocket ping + 2.5s dead-socket liveness watchdog
 * - Pings gated by Main-thread UI liveness so daemon's 5s safety watchdog still fires on UI freeze
 * - Emergency disengage fires BOTH verified-open WS `disable_weight` and fast HTTP fallback in parallel
 */
class LocalDaemonFailSafeClient(
    private val daemonBaseUrlProvider: () -> String,
    private val scope: CoroutineScope,
    private val uiAliveCheck: () -> Boolean = { true },
    client: OkHttpClient? = null
) {
    private val wsClient: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(2000, TimeUnit.MILLISECONDS)
        .writeTimeout(500, TimeUnit.MILLISECONDS)
        .pingInterval(2, TimeUnit.SECONDS)
        .build()

    private val emergencyHttpClient: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(250, TimeUnit.MILLISECONDS)
        .readTimeout(500, TimeUnit.MILLISECONDS)
        .writeTimeout(250, TimeUnit.MILLISECONDS)
        .build()

    // The daemon releases the hardware and launches Android before acknowledging Stock mode.
    private val stockHandoffHttpClient = emergencyHttpClient.newBuilder()
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    // Motor fault recovery / Custom-mode bring-up may reopen serial, send disengage, wait for
    // the board's off-confirmation settle window, and run bring-up checks before replying.
    private val recoveryHttpClient = emergencyHttpClient.newBuilder()
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    // Going to sleep: the board's off-confirmation and a profile write, about a second.
    private val sleepHttpClient = emergencyHttpClient.newBuilder()
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    // Waking: the daemon waits up to 10 s for the motor port, then brings the board up.
    private val wakeHttpClient = emergencyHttpClient.newBuilder()
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    // Returning from Stock Tonal tears down machineclient2, disables mcb.service, locks
    // /dev/ttyACM*, and re-initializes the motor; normal teardown budget can reach 90s.
    private val customSwitchHttpClient = emergencyHttpClient.newBuilder()
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(95, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _lastLocalTelemetry = MutableStateFlow<TelemetryFrame?>(null)
    val lastLocalTelemetry: StateFlow<TelemetryFrame?> = _lastLocalTelemetry.asStateFlow()

    /**
     * Called, in socket order, when the daemon is on the motor board: it says it is waking it, or a frame
     * reads a live link and no sleep. What it says next about that link counts. True for the former: a wake.
     */
    @Volatile
    var onMotorSupervised: ((waking: Boolean) -> Unit)? = null

    /** Whether this kiosk put the motor to sleep and hasn't woken it yet, whatever the socket does. */
    @Volatile
    var motorPutToSleep: (() -> Boolean)? = null
    private val frameCounter = TelemetryFrameCounter()

    /**
     * Frames received so far and the current run of frames reporting weight off, read together.
     * [lastLocalTelemetry] keeps its last frame after the socket closes, so callers that need a
     * fresh reading compare snapshots taken before and after a request.
     */
    fun telemetrySnapshot(): TelemetryFrameCounter.Snapshot = frameCounter.snapshot()

    private val boardFrameCounter = TelemetryFrameCounter()

    /** [telemetrySnapshot] of the board's own readings alone, for a wake: no link_lost or snapshot frame reads off here. */
    fun boardTelemetrySnapshot(): TelemetryFrameCounter.Snapshot = boardFrameCounter.snapshot()

    private val _localTelemetry = MutableSharedFlow<TelemetryFrame>(extraBufferCapacity = 32)
    val localTelemetry: SharedFlow<TelemetryFrame> = _localTelemetry.asSharedFlow()

    private val _localTelemetryFrames = MutableSharedFlow<LocalTelemetryFrame>(extraBufferCapacity = 32)
    internal val localTelemetryFrames: SharedFlow<LocalTelemetryFrame> = _localTelemetryFrames.asSharedFlow()

    private val _localSafety = MutableSharedFlow<SafetyEvent>(extraBufferCapacity = 8)
    val localSafety: SharedFlow<SafetyEvent> = _localSafety.asSharedFlow()

    private val _localHandleEvents = MutableSharedFlow<HandleEvent>(extraBufferCapacity = 16)
    val localHandleEvents: SharedFlow<HandleEvent> = _localHandleEvents.asSharedFlow()

    private val _localErrors = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val localErrors: SharedFlow<String> = _localErrors.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null

    // Guards opening a socket together with recording it in [webSocket]; see openSocket().
    private val socketLock = Any()
    @Volatile
    private var lastFrameAtMs: Long = 0L
    /** When the last telemetry frame arrived, as [System.nanoTime], or Long.MIN_VALUE for none yet. */
    @Volatile
    private var lastTelemetryNanoTime: Long = Long.MIN_VALUE

    /** Unit tests only: runs on the reader thread with each frame, after it is published and before it is stamped. */
    @Volatile
    internal var betweenTelemetryWritesForTest: ((TelemetryFrame) -> Unit)? = null

    /**
     * Whether a telemetry frame arrived within [windowMs]. Each frame is published
     * ([lastLocalTelemetry]) before it is stamped, so a fresh stamp always comes with that frame (or
     * a newer one) already visible.
     */
    fun isLastTelemetryFresh(windowMs: Long): Boolean {
        val last = lastTelemetryNanoTime
        if (last == Long.MIN_VALUE) return false
        return (System.nanoTime() - last) / 1_000_000L in 0L..windowMs
    }

    /**
     * When the last telemetry frame arrived, as [System.nanoTime] (so a caller can put it on its own
     * monotonic clock), or null if none has yet. Stamped after the frame is published, as for
     * [isLastTelemetryFresh]. Kept across reconnects: pair it with [hasReconciledCurrentConnection].
     */
    fun lastTelemetryReceivedNanoTime(): Long? = lastTelemetryNanoTime.takeIf { it != Long.MIN_VALUE }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * Called with every telemetry frame, on the socket's reader thread in frame order, so it can't
     * race the frames around it. firstOfConnection marks the first frame of each new connection, and
     * previousAccessory is the attachment the daemon reported in the last frame before it (null if
     * none yet). Used to put the attachment back after a daemon restart; keep it non-blocking.
     */
    @Volatile
    var onTelemetryAccessory: ((frame: TelemetryFrame, firstOfConnection: Boolean, previousAccessory: String?) -> Unit)? = null

    /**
     * Called with each refusal of a load sent with `require_disengaged`
     * ([WsInboundMessage.ServerError.isLoadRefusal]: [command] set_weight or set_accessory, [code]
     * ENGAGED or LINK_LOST), on the socket's reader thread, with the socket [ws] it came on (the
     * daemon answers a connection's commands in order, and only on that connection). While set,
     * such a refusal isn't also emitted on [localErrors]: whoever sent the load says what it means.
     * Keep it non-blocking.
     */
    @Volatile
    var onLoadRefused: ((ws: WebSocket, command: String, code: String) -> Unit)? = null

    private val frameLock = Any()

    /** Pings sent and pongs received on one socket: the daemon answers each ping in order, after all it read before. */
    private class SocketPings(val ws: WebSocket) {
        var sent = 0L
        var ponged = 0L
    }

    /**
     * A weight the kiosk sent on [ws], followed by a ping ([pingAfter]): [confirmed] once a frame on that socket after
     * the ping's pong shows it ([shows]). The daemon answers the ping only once it has run the send (a refusal comes
     * back first), so such a frame says the motor had that weight after the send, which a frame alone can't (one
     * built before a load still on its way can show the same weight). Not the first frame after the pong, whatever
     * it shows: the daemon sends each frame from a task of its own, so one built just before it took the weight can
     * still be on its way behind the pong (skipping one narrows that; it doesn't rule out several held up behind a
     * slow client). Never a `link_lost` frame, whose values aren't live. Never once the daemon answered an error
     * for a weight on that socket before the pong ([failed]): the send may not have gone in.
     */
    class WeightAck internal constructor(
        internal val ws: WebSocket,
        internal val ping: Long,
        internal val shows: (TelemetryFrame) -> Boolean
    ) {
        /** Frames on [ws] since the pong, or -1 until it. Written under [pingLock]. */
        @Volatile
        internal var framesAfterPong = -1
        /** An error the daemon answered for a weight (or for no command) on [ws] before the pong. Guarded by [pingLock]. */
        internal var failed = false
        @Volatile
        var confirmed = false
            internal set
    }

    /**
     * Guards [pings] and [pendingAck]. A leaf lock: nothing is taken under it (only a non-blocking socket send), and it
     * is taken under [expectationLock] or the repository's telemetryLock.
     */
    private val pingLock = Any()
    private var pings: SocketPings? = null
    /** The newest [WeightAck] (one at a time: a newer send replaces it). */
    private var pendingAck: WeightAck? = null

    /** Sends a ping on [ws] if it is still the open connection, counted for [WeightAck]. Under [pingLock]. */
    private fun sendPingLocked(ws: WebSocket): Long? {
        val p = pings?.takeIf { it.ws === ws } ?: return null
        if (!sendOn(ws, buildJsonObject { put("type", "ping") })) return null
        p.sent += 1
        return p.sent
    }

    /** Whether the main thread is alive, so a ping may feed the daemon's heartbeat ([pingAfter]). */
    fun isUiAlive(): Boolean = uiAliveCheck()

    /**
     * Right after a `set_weight` the caller queued on [ws]: a ping behind it, whose pong means the daemon has run
     * that send. Returns the [WeightAck] that a later frame showing the weight ([shows]) confirms, or null if [ws]
     * is no longer the open connection, or the main thread isn't alive: a ping feeds the daemon's heartbeat, which
     * only a live UI may do ([startPingLoop]); without one the send just isn't acknowledged. It replaces any earlier
     * one.
     */
    fun pingAfter(ws: WebSocket, shows: (TelemetryFrame) -> Boolean): WeightAck? = synchronized(pingLock) {
        if (!uiAliveCheck()) return null
        val ping = sendPingLocked(ws) ?: return null
        WeightAck(ws, ping, shows).also { pendingAck = it }
    }

    /** In socket order, before the frame is passed on: a [WeightAck] that frame confirms is confirmed before it is handled. */
    private fun noteFrameForAck(ws: WebSocket, frame: TelemetryFrame) = synchronized(pingLock) {
        val ack = pendingAck ?: return
        if (ack.ws !== ws || ack.confirmed || ack.failed || ack.framesAfterPong < 0) return
        ack.framesAfterPong += 1
        if (ack.framesAfterPong >= 2 && !frame.linkLost && ack.shows(frame)) ack.confirmed = true
    }

    /** In socket order: an error for a weight (or for no command) before the pong of a [WeightAck] on [ws] fails it. */
    private fun noteErrorForAck(ws: WebSocket, command: String?) = synchronized(pingLock) {
        if (!command.isNullOrEmpty() && command != "set_weight") return
        val ack = pendingAck ?: return
        if (ack.ws === ws && ack.framesAfterPong < 0) ack.failed = true
    }

    private fun notePong(ws: WebSocket) = synchronized(pingLock) {
        val p = pings?.takeIf { it.ws === ws } ?: return
        p.ponged += 1
        val ack = pendingAck ?: return
        if (ack.ws === ws && ack.framesAfterPong < 0 && p.ponged >= ack.ping) ack.framesAfterPong = 0
    }
    private var lastSeenAccessory: String? = null
    /** The socket whose first frame has been through [onTelemetryAccessory] (see [hasReconciledCurrentConnection]). */
    @Volatile
    private var reconciledSocket: WebSocket? = null

    /**
     * True once the current connection's first frame has been through [onTelemetryAccessory] (so a
     * daemon restart on HANDLES has been seen and its restore queued). Until then, nothing this link
     * reported before, including a frame from a previous connection, shows the motor's state now.
     */
    fun hasReconciledCurrentConnection(): Boolean {
        val ws = currentSocket() ?: return false
        return ws === reconciledSocket
    }

    /**
     * True while a connection is open but its first frame hasn't been through [onTelemetryAccessory]
     * yet: the daemon may just have restarted on HANDLES, and nothing else (not even a fresh frame
     * relayed by the server, which may predate the restart) shows that yet.
     */
    /**
     * Whether [ws] is a connection whose first frame has been through [onTelemetryAccessory]. Checked
     * on the socket an engage actually picked, so a connection that opened after the admission check
     * can't carry the enable before its restore. The flag is set only after the callback returns,
     * and the restore it queues needs the gate's lock, so while an engage holds that lock a socket
     * can't become reconciled without its restore already being in the handoff.
     */
    fun isReconciled(ws: WebSocket): Boolean = ws === reconciledSocket

    fun isConnectionAwaitingFirstFrame(): Boolean {
        val ws = currentSocket() ?: return false
        return ws !== reconciledSocket
    }
    @Volatile
    private var reconnectJob: Job? = null
    @Volatile
    private var pingJob: Job? = null

    private val started = AtomicBoolean(false)

    /**
     * The attachment last declared with [expectAccessoryDirect] (null: cleared), and whether one was
     * declared at all; likewise the button-engage hold last set with [setButtonEngageHold]. The
     * declaration (once made) and a set hold are replayed as the first commands on every new socket
     * ([socketListener]'s onOpen); a cleared hold goes out on that socket's first pong or frame
     * (sendHoldOnce, which also sends a set one that couldn't go out while the socket opened). Guarded
     * by [expectationLock], which also covers marking a new socket connected, so a value set while it
     * opens is either sent on it when it opens or sent over it afterwards, never lost.
     */
    private val expectationLock = Any()
    private var declaredAccessory: String? = null
    private var accessoryDeclared = false
    private var buttonEngageHeld = false
    /** The socket a hold value last went out on (guarded by [expectationLock]): see [sendHoldOnce]. */
    private var holdSentOn: WebSocket? = null
    /** The off-Tonal step hold last set with [setOffTonalStep]; replayed as the button-engage hold is. */
    private var offTonalHeld = false
    /** The socket an off-Tonal value last went out on (guarded by [expectationLock]): see [sendHoldOnce]. */
    private var offTonalSentOn: WebSocket? = null

    /**
     * Whether the kiosk shows an off-Tonal exercise now (set by the repository before [start]; lock-free, it only reads
     * the UI state). Read before the off-Tonal hold is first replayed on each socket ([offTonalHeldForReplayLocked]),
     * so a new client (a kiosk process after a restart) whose repository hasn't set the hold yet never sends a
     * cleared one first while such an exercise shows: the daemon, which keeps the hold across a kiosk restart, would
     * let a button press engage until the repository's first frame set it again.
     */
    @Volatile
    var offTonalShownCheck: (() -> Boolean)? = null

    /** Under [expectationLock]: the off-Tonal hold to replay, set first if the exercise shown now is off-Tonal. */
    private fun offTonalHeldForReplayLocked(): Boolean {
        if (!offTonalHeld && runCatching { offTonalShownCheck?.invoke() }.getOrNull() == true) offTonalHeld = true
        return offTonalHeld
    }

    private fun safeLoopbackBaseUrl(): String =
        SwonalPreferences.normalizeLoopbackDaemonUrl(daemonBaseUrlProvider())

    fun start() {
        if (!started.compareAndSet(false, true)) return
        connectLoop()
    }

    fun stop() {
        started.set(false)
        reconnectJob?.cancel()
        reconnectJob = null
        val closing = synchronized(socketLock) {
            pingJob?.cancel()
            pingJob = null
            val ws = webSocket
            webSocket = null
            _connected.value = false
            ws
        }
        closing?.close(1000, "Stopped")
    }

    fun reconnectNow() {
        if (!started.get()) {
            start()
            return
        }
        val cancelled = synchronized(socketLock) {
            pingJob?.cancel()
            pingJob = null
            val ws = webSocket
            webSocket = null
            _connected.value = false
            ws
        }
        cancelled?.cancel()
    }

    private fun connectLoop() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            var backoffMs = 500L
            while (isActive && started.get()) {
                if (!_connected.value && webSocket == null) {
                    openSocket()
                    backoffMs = (backoffMs * 2).coerceAtMost(4000L)
                } else {
                    backoffMs = 500L
                }
                delay(backoffMs)
            }
        }
    }

    private fun openSocket() {
        val wsUrl = SwonalPreferences.toWebSocketUrl(safeLoopbackBaseUrl())
        val req = Request.Builder().url(wsUrl).build()
        // OkHttp runs the handshake on its own thread, so onFailure can arrive before
        // newWebSocket() returns (a refused loopback connect while the daemon restarts takes well
        // under a millisecond). Without the lock, onFailure then saw webSocket still null, ignored
        // itself, and the assignment below stored a socket that had already failed: connectLoop()
        // waits for webSocket == null and never opened another one. The lock makes the callbacks
        // wait until webSocket points at their socket.
        synchronized(socketLock) {
            if (!started.get()) return
            webSocket = wsClient.newWebSocket(req, socketListener())
        }
    }

    private fun socketListener() = object : WebSocketListener() {
        private var awaitingFirstFrame = true
        /** Marks this socket's handle events for presses the daemon held ([HandleEvent.heldByDaemon]); one per socket, so no socket is passed. */
        private val heldPresses = HeldButtonPressMatcher()

        override fun onOpen(ws: WebSocket, response: Response) {
            val current = synchronized(socketLock) { started.get() && webSocket === ws }
            if (!current) {
                ws.close(1000, "Stale socket")
                return
            }
            lastFrameAtMs = System.currentTimeMillis()
            synchronized(expectationLock) {
                // Before anything else can go out on this socket (sendIfOpen waits for
                // _connected): the daemon may have restarted, or the kiosk changed the step
                // while the link was down. The owed set_accessory follows later, on weight off.
                if (accessoryDeclared) ws.send(SwonalJson.encodeToString(expectAccessoryPayload(declaredAccessory)))
                // The button-engage hold, if set: the daemon keeps it in memory only (a daemon restart
                // clears it), so it goes out as the first command after the declaration. A cleared one goes
                // out once the daemon has answered a ping or sent a frame on this socket ([sendHoldOnce]):
                // that adds no write at open, where an extra one, if the daemon closes the socket at once
                // without reading, can make OkHttp drop the frame it had just sent (the write fails on the
                // reset and closes the socket before that frame is read).
                if (buttonEngageHeld && ws.send(SwonalJson.encodeToString(holdButtonEngagePayload(true)))) {
                    holdSentOn = ws
                }
                // The off-Tonal step hold likewise: a set one at once, a cleared one on the first pong or frame. Set from
                // the exercise shown first, so a new client never replays a cleared one while an off-Tonal move shows.
                if (offTonalHeldForReplayLocked() && ws.send(SwonalJson.encodeToString(offTonalStepPayload(true)))) {
                    offTonalSentOn = ws
                }
                // Counted afresh: pongs answer this socket's pings only.
                synchronized(pingLock) {
                    pings = SocketPings(ws)
                    pendingAck = null
                }
                val stillCurrent = synchronized(socketLock) {
                    if (!started.get() || webSocket !== ws) {
                        false
                    } else {
                        _connected.value = true
                        true
                    }
                }
                if (!stillCurrent) {
                    ws.close(1000, "Stale socket")
                    return
                }
            }
            startPingLoop(ws)
        }

        override fun onMessage(ws: WebSocket, text: String) {
            lastFrameAtMs = System.currentTimeMillis()
            when (val msg = WsMessageParser.parse(text)) {
                is WsInboundMessage.Telemetry -> {
                    // The receipt time is taken first, so a pause before the stamp is written can't date
                    // this frame after a request made meanwhile; the frame is published before its stamp
                    // becomes visible, so a fresh stamp never vouches for the frame before it
                    // (isLastTelemetryFresh, lastTelemetryReceivedNanoTime).
                    val receivedAt = System.nanoTime()
                    _lastLocalTelemetry.value = msg.frame
                    betweenTelemetryWritesForTest?.invoke(msg.frame)
                    lastTelemetryNanoTime = receivedAt
                    noteAccessory(ws, msg.frame)
                    noteFrameForAck(ws, msg.frame)
                    // A sleeping motor's frame only says the daemon is alive: nobody is reading the
                    // board, so its "off" confirms nothing.
                    if (msg.frame.motorState != DeepSleepPolicy.MOTOR_STATE_SLEEPING) {
                        frameCounter.record(msg.frame.weightEnabled)
                        // A link_lost or snapshot frame isn't the board reading off; one reading on still counts.
                        if (msg.frame.weightEnabled || (!msg.frame.linkLost && !msg.frame.snapshot)) {
                            boardFrameCounter.record(msg.frame.weightEnabled)
                        } else if (msg.frame.linkLost) {
                            boardFrameCounter.endOffRun()
                        }
                        if (!msg.frame.linkLost) onMotorSupervised?.invoke(false)
                    }
                    _localTelemetryFrames.tryEmit(LocalTelemetryFrame(msg.frame, receivedAt))
                    _localTelemetry.tryEmit(msg.frame)
                    sendHoldOnce(ws)
                }
                is WsInboundMessage.MotorSleep -> if (msg.status == "waking") onMotorSupervised?.invoke(true)
                is WsInboundMessage.Safety -> {
                    heldPresses.onSafetyEvent(msg.event.reason, monotonicMs(), null)
                    _localSafety.tryEmit(msg.event)
                }
                // Marked here, in socket order: the safety and handle flows are collected separately.
                is WsInboundMessage.Handle -> _localHandleEvents.tryEmit(
                    if (heldPresses.isHeldToggle(msg.event.action, monotonicMs(), null)) msg.event.copy(heldByDaemon = true)
                    else msg.event
                )
                is WsInboundMessage.ServerError -> {
                    noteErrorForAck(ws, msg.command)
                    val refused = onLoadRefused
                    when {
                        // A refused declaration or hold changes nothing on the motor: not worth a message.
                        msg.command == "expect_accessory" || msg.command == HOLD_BUTTON_ENGAGE ||
                            msg.command == OFF_TONAL_STEP -> Unit
                        msg.isLoadRefusal && refused != null ->
                            runCatching { refused(ws, msg.command.orEmpty(), msg.code.orEmpty()) }
                        else -> _localErrors.tryEmit(msg.message)
                    }
                }
                WsInboundMessage.Pong -> {
                    notePong(ws)
                    sendHoldOnce(ws)
                }
                else -> Unit
            }
        }

        /**
         * On each frame (once it is passed on) and pong, until the hold has gone out on [ws]: sends it the current
         * value. A cleared hold mostly, as a daemon that outlived a kiosk process (crash, update) may still hold for a step
         * load this process never saw (a hold left that way only refuses button presses until then, never engages
         * anything); a set one too if it was set while [ws] was opening, before it could be sent on it.
         */
        private fun sendHoldOnce(ws: WebSocket) {
            synchronized(expectationLock) {
                if (holdSentOn !== ws && sendOn(ws, holdButtonEngagePayload(buttonEngageHeld))) holdSentOn = ws
                if (offTonalSentOn !== ws && sendOn(ws, offTonalStepPayload(offTonalHeldForReplayLocked()))) offTonalSentOn = ws
            }
        }

        private fun noteAccessory(ws: WebSocket, frame: TelemetryFrame) {
            synchronized(frameLock) {
                val first = awaitingFirstFrame
                awaitingFirstFrame = false
                runCatching { onTelemetryAccessory?.invoke(frame, first, lastSeenAccessory) }
                lastSeenAccessory = frame.accessory
                // Only after the callback: an engage that checks before then still sees false.
                if (first) reconciledSocket = ws
            }
        }

        override fun onClosing(ws: WebSocket, code: Int, reason: String) {
            ws.close(1000, null)
        }

        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
            dropIfCurrent(ws)
        }

        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
            dropIfCurrent(ws)
        }
    }

    private fun dropIfCurrent(ws: WebSocket) {
        synchronized(socketLock) {
            if (webSocket !== ws) return
            webSocket = null
            _connected.value = false
            pingJob?.cancel()
        }
    }

    private fun startPingLoop(targetWs: WebSocket) {
        synchronized(socketLock) {
            if (!started.get() || webSocket !== targetWs) return
            pingJob?.cancel()
            pingJob = scope.launch(Dispatchers.IO) {
                while (isActive && _connected.value) {
                    val currentWs = synchronized(socketLock) { webSocket }
                    if (currentWs !== targetWs) break
                    val now = System.currentTimeMillis()
                    // Detect half-open / stalled local socket within 2.5s
                    if (lastFrameAtMs > 0L && now - lastFrameAtMs > 2500L) {
                        val dropped = synchronized(socketLock) {
                            if (webSocket === targetWs) {
                                webSocket = null
                                _connected.value = false
                                targetWs
                            } else {
                                null
                            }
                        }
                        dropped?.cancel()
                        break
                    }
                    // Only feed daemon's 5s hardware safety watchdog when Main UI thread is alive
                    if (uiAliveCheck()) {
                        // Counted for WeightAck; uncounted on a socket the count isn't for (its pongs aren't counted
                        // either), so the heartbeat never depends on that bookkeeping.
                        synchronized(pingLock) { sendPingLocked(targetWs) ?: sendOn(targetWs, buildJsonObject { put("type", "ping") }) }
                    }
                    delay(1500L)
                }
            }
        }
    }

    private fun sendIfOpen(payload: JsonObject): Boolean {
        if (!_connected.value) return false
        val ws = webSocket ?: return false
        return ws.send(SwonalJson.encodeToString(payload))
    }

    /** The socket to the daemon while it is open, or null. Identifies one connection. */
    fun currentSocket(): WebSocket? = if (_connected.value) webSocket else null

    /**
     * Queues [payload] on [ws] only if it is still the open connection, so messages meant to follow
     * each other never end up on two different connections.
     */
    private fun sendOn(ws: WebSocket, payload: JsonObject): Boolean =
        _connected.value && webSocket === ws && ws.send(SwonalJson.encodeToString(payload))

    /** [requireDisengaged]: see [REQUIRE_DISENGAGED]; a refusal comes back to [onLoadRefused]. */
    fun setAccessoryOn(ws: WebSocket, accessory: String, requireDisengaged: Boolean = false): Boolean =
        sendOn(ws, buildJsonObject {
            put("type", "set_accessory")
            put("accessory", accessory)
            if (requireDisengaged) put(REQUIRE_DISENGAGED, true)
        })

    /** Like [setWeightDirect], on [ws] only; [requireDisengaged] as for [setAccessoryOn]. */
    fun setWeightOn(ws: WebSocket, weightLb: Double, profile: String, modifierPct: Int, requireDisengaged: Boolean = false): Boolean =
        sendOn(ws, buildJsonObject {
            put("type", "set_weight")
            put("weight_lb", weightLb)
            put("profile", profile)
            put("modifier_pct", modifierPct)
            if (requireDisengaged) put(REQUIRE_DISENGAGED, true)
        })

    fun enableWeightOn(ws: WebSocket): Boolean = sendOn(ws, buildJsonObject { put("type", "enable_weight") })

    /**
     * Safety-first emergency disengage, over both local paths: a WS `disable_weight` (best effort,
     * queued first so it stays ahead of anything sent next on this socket) and the daemon's
     * dedicated loopback HTTP endpoint, up to 3 attempts 80 ms apart, the WS send repeated on each.
     *
     * Returns true only once the daemon has acknowledged it: the HTTP endpoint answers after the
     * daemon's disable write. A WS send only proves the message was queued (the socket can be
     * half-dead), so it never counts and never skips a retry. Callers that gate a hand-off on this
     * (e.g. [SwonalRepository.disableWeightAndAwait] before Stock mode) rely on that.
     */
    suspend fun emergencyDisableWeight(): Boolean {
        repeat(3) { attempt ->
            sendIfOpen(buildJsonObject { put("type", "disable_weight") })
            // A sleeping motor is woken first, and the answer comes only then: the first attempt waits for it.
            // By its last frame only while its socket is up: one from a daemon since gone says nothing about this
            // one. Without a socket, by this kiosk's own sleep ([motorPutToSleep]).
            val asleep = attempt == 0 && (motorPutToSleep?.invoke() == true || (_connected.value &&
                _lastLocalTelemetry.value?.motorState == DeepSleepPolicy.MOTOR_STATE_SLEEPING))
            if (postEmergencyDisableHttp(if (asleep) wakeHttpClient else emergencyHttpClient)) return true
            if (attempt < 2) delay(80L)
        }
        return false
    }

    /** Same as [emergencyDisableWeight]: true only once the daemon's HTTP disable endpoint answered. */
    suspend fun disableWeightAcknowledged(): Boolean = emergencyDisableWeight()

    fun enableWeightDirect(): Boolean =
        sendIfOpen(buildJsonObject { put("type", "enable_weight") })

    /**
     * Queues `disable_weight` on the open socket right away, on the caller's thread, so anything the
     * caller sends next on this socket reaches the daemon after it. [emergencyDisableWeight] is still
     * the fail-safe (HTTP fallback, retries); sending disable twice is harmless.
     */
    fun disableWeightDirect(): Boolean =
        sendIfOpen(buildJsonObject { put("type", "disable_weight") })

    fun setWeightDirect(weightLb: Double, profile: String, modifierPct: Int): Boolean {
        return sendIfOpen(
            buildJsonObject {
                put("type", "set_weight")
                put("weight_lb", weightLb)
                put("profile", profile)
                put("modifier_pct", modifierPct)
            }
        )
    }

    fun setAccessoryDirect(accessory: String): Boolean {
        return sendIfOpen(
            buildJsonObject {
                put("type", "set_accessory")
                put("accessory", accessory)
            }
        )
    }

    /**
     * Declares to the daemon the attachment of the step the kiosk shows (null clears it): while it
     * differs from the daemon's active attachment, a Smart Handle / Bar button press can't engage
     * (the daemon broadcasts a `safety_event` ACCESSORY_PENDING instead). Remembered and sent again
     * first on every new socket, so it holds across a reconnect or a daemon restart. Fire and
     * forget: nothing waits for the reply, and a daemon without the command ignores it.
     * @return whether it went out now (false: it goes out when the socket opens).
     */
    fun expectAccessoryDirect(accessory: String?): Boolean = synchronized(expectationLock) {
        declaredAccessory = accessory
        accessoryDeclared = true
        sendIfOpen(expectAccessoryPayload(accessory))
    }

    /** Whether [expectAccessoryDirect] was called yet, and what it declared. */
    fun accessoryDeclaration(): Pair<Boolean, String?> = synchronized(expectationLock) { accessoryDeclared to declaredAccessory }

    private fun expectAccessoryPayload(accessory: String?): JsonObject = buildJsonObject {
        put("type", "expect_accessory")
        put("accessory", if (accessory == null) JsonNull else JsonPrimitive(accessory))
    }

    /**
     * Asks the daemon to hold ([held] true) or stop holding Smart Handle / Bar button engages: while
     * held, a press that would turn the weight on is refused (the daemon broadcasts a `safety_event`
     * STEP_LOAD_PENDING instead). A press that turns the weight off, and an app's own Weight On, are
     * never held. Sent only when [held] differs from the last value set here. On every new socket a
     * set hold also goes out right after the declaration, before the ping loop starts; a cleared one
     * on the socket's first pong or frame (socketListener's sendHoldOnce), so a hold left on the daemon
     * by an earlier connection or kiosk process is cleared as soon as this one answers (until then it
     * stays: the daemon keeps it across a disconnect). Cheap when unchanged: called on every
     * telemetry frame. Fire and forget: nothing waits for a reply, and a daemon without the command
     * ignores it.
     */
    fun setButtonEngageHold(held: Boolean) {
        synchronized(expectationLock) {
            if (buttonEngageHeld == held) return
            buttonEngageHeld = held
            val ws = currentSocket() ?: return
            if (sendOn(ws, holdButtonEngagePayload(held))) holdSentOn = ws
        }
    }

    private fun holdButtonEngagePayload(held: Boolean): JsonObject = buildJsonObject {
        put("type", HOLD_BUTTON_ENGAGE)
        put("held", held)
    }

    /**
     * Tells the daemon whether the exercise the kiosk shows is done off the Tonal ([held] true): while it is, a Smart
     * Handle / Bar press that would turn the weight on is refused (the daemon broadcasts a `safety_event`
     * OFF_TONAL_STEP instead). A press that turns the weight off is never held. Sent and replayed as
     * [setButtonEngageHold] is: only when it changes, a set one first thing on every new socket, a cleared one on the
     * socket's first pong or frame. Cheap when unchanged: called on every telemetry frame. Fire and forget: a daemon
     * without the command ignores it (the motor's lowest weight, which the kiosk loads on such a step, is then all
     * a press can engage).
     */
    fun setOffTonalStep(held: Boolean) {
        synchronized(expectationLock) {
            if (offTonalHeld == held) return
            offTonalHeld = held
            val ws = currentSocket() ?: return
            if (sendOn(ws, offTonalStepPayload(held))) offTonalSentOn = ws
        }
    }

    /** The off-Tonal step hold last set with [setOffTonalStep]. */
    fun offTonalStepHeld(): Boolean = synchronized(expectationLock) { offTonalHeld }

    private fun offTonalStepPayload(held: Boolean): JsonObject = buildJsonObject {
        put("type", OFF_TONAL_STEP)
        put("held", held)
    }

    fun resetRepsDirect(): Boolean =
        sendIfOpen(buildJsonObject { put("type", "reset_reps") })

    suspend fun fetchDirectHealth(): DaemonHealth? = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/health"
        runCatching {
            val req = Request.Builder().url(url).get().build()
            emergencyHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                SwonalJson.decodeFromString<DaemonHealth>(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /**
     * Asks the daemon to hand the motor to stock Tonal, after marking motor ownership uncertain for
     * the rest of this boot ([com.swonal.kiosk.util.StockTonalControl.trackOwnershipChange]).
     */
    suspend fun switchToStockModeDirect(): Boolean =
        com.swonal.kiosk.util.StockTonalControl.trackOwnershipChange {
            withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url("${safeLoopbackBaseUrl()}/api/mode/stock")
                        .post("{}".toRequestBody(jsonMediaType))
                        .build()
                    stockHandoffHttpClient.newCall(req).execute().use { it.isSuccessful }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            }
        }

    suspend fun switchToCustomModeDetailed(): CustomSwitchResult = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mode/custom"
        try {
            val req = Request.Builder()
                .url(url)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            customSwitchHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) CustomSwitchResult.SUCCESS else CustomSwitchResult.REFUSED
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: InterruptedIOException) {
            CustomSwitchResult.TIMEOUT
        } catch (_: IOException) {
            CustomSwitchResult.UNREACHABLE
        }
    }

    suspend fun switchToCustomModeDirect(): Boolean =
        switchToCustomModeDetailed() == CustomSwitchResult.SUCCESS

    /**
     * Requests safe recovery from a motor FAULT state via `/api/motor/clear-fault` (falling back
     * to `/api/mode/custom` on older daemons that predate the endpoint). The daemon disengages
     * and requires fresh board telemetry confirming resistance is off before clearing FAULT.
     */
    suspend fun clearMotorFaultDirect(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val base = safeLoopbackBaseUrl()
        val clearResult = runCatching {
            val req = Request.Builder()
                .url("$base/api/motor/clear-fault")
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            recoveryHttpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                Triple(resp.code, resp.isSuccessful, body)
            }
        }
        val (code, ok, body) = clearResult.getOrElse { err ->
            return@withContext false to (err.message ?: "Local daemon unreachable")
        }
        if (ok) return@withContext true to "Motor fault cleared"
        if (code == 404) {
            val fallbackOk = switchToCustomModeDirect()
            return@withContext if (fallbackOk) {
                true to "Motor re-initialized via Custom mode"
            } else {
                false to "Motor recovery failed — check Diagnostics"
            }
        }
        val detail = runCatching {
            SwonalJson.parseToJsonElement(body).jsonObject["detail"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        false to (detail?.takeIf { it.isNotBlank() } ?: "Motor recovery refused (HTTP $code)")
    }

    /** Asks the daemon to put the motor in deep sleep; answered once it has, or with why not. */
    suspend fun sleepMotorDirect(): DeepSleepCoordinator.SleepReply {
        val (code, state, detail) = postMotorState("/api/motor/sleep", sleepHttpClient)
        return DeepSleepPolicy.sleepReply(code, state, detail)
    }

    /** Asks the daemon to wake the motor; answered once the board confirmed the weight off. */
    suspend fun wakeMotorDirect(screenStaysOn: Boolean): DeepSleepCoordinator.WakeReply {
        val body = buildJsonObject { put("screen_stays_on", screenStaysOn) }.toString()
        val (code, state, detail) = postMotorState("/api/motor/wake", wakeHttpClient, body)
        return DeepSleepPolicy.wakeReply(code, state, detail)
    }

    /** POSTs to [path]: the HTTP code (null: no answer) and the reply's `state` and `detail`. */
    private suspend fun postMotorState(path: String, client: OkHttpClient, json: String = "{}"): Triple<Int?, String?, String?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url("${safeLoopbackBaseUrl()}$path").post(json.toRequestBody(jsonMediaType)).build()
                client.newCall(req).execute().use { resp ->
                    val body = runCatching { SwonalJson.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject }.getOrNull()
                    fun text(key: String) = (body?.get(key) as? JsonPrimitive)?.contentOrNull
                    Triple<Int?, String?, String?>(resp.code, text("state"), text("detail"))
                }
            }.getOrElse { Triple(null, null, it.message) }
        }

    suspend fun getCalibrationDirect(): CalibrationStatus? = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/calibration"
        runCatching {
            val req = Request.Builder().url(url).get().build()
            emergencyHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                SwonalJson.decodeFromString<CalibrationStatus>(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    suspend fun zeroCalibrationDirect(): CalibrationStatus? = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/calibration/zero"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            emergencyHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                SwonalJson.decodeFromString<CalibrationStatus>(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    suspend fun triggerMockBleDirect(action: String): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mock/ble-event"
        runCatching {
            val body = SwonalJson.encodeToString(buildJsonObject { put("action", action) })
                .toRequestBody(jsonMediaType)
            val req = Request.Builder().url(url).post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun triggerMockBarTiltDirect(
        delta: Double = 48.0,
        durationSec: Double = 0.7,
        autoEnable: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mock/bar-tilt"
        runCatching {
            val body = SwonalJson.encodeToString(
                buildJsonObject {
                    put("delta", delta)
                    put("duration_sec", durationSec)
                    put("auto_enable", autoEnable)
                }
            ).toRequestBody(jsonMediaType)
            val req = Request.Builder().url(url).post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun setMockArmPositionsDirect(exercise: Exercise): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mock/arm-positions"
        runCatching {
            val body = SwonalJson.encodeToString(
                buildJsonObject {
                    put("accessory", exercise.accessory)
                    put("height_left", exercise.recommendedHeight)
                    put("height_right", exercise.recommendedHeight)
                    put("rot_left", exercise.recommendedRotation)
                    put("rot_right", exercise.recommendedRotation)
                    put("angle_left", exercise.recommendedAngle)
                    put("angle_right", exercise.recommendedAngle)
                }
            ).toRequestBody(jsonMediaType)
            val req = Request.Builder().url(url).post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun postDirectJson(path: String, jsonBody: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val url = "${safeLoopbackBaseUrl()}$cleanPath"
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(jsonMediaType))
            .build()
        emergencyHttpClient.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    suspend fun getDirectJson(path: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val url = "${safeLoopbackBaseUrl()}$cleanPath"
        val req = Request.Builder().url(url).get().build()
        emergencyHttpClient.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    enum class ExperimentalModesSyncResult {
        SYNCED,
        UNSUPPORTED_DAEMON,
        FAILED
    }

    suspend fun setExperimentalModesDirectWithResult(enabled: Boolean): ExperimentalModesSyncResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = SwonalJson.encodeToString(buildJsonObject { put("enabled", enabled) })
                val (code, _) = postDirectJson("/api/motor/experimental-modes", body)
                when {
                    code in 200..299 -> ExperimentalModesSyncResult.SYNCED
                    code == 404 || code == 405 -> ExperimentalModesSyncResult.UNSUPPORTED_DAEMON
                    else -> ExperimentalModesSyncResult.FAILED
                }
            }.getOrDefault(ExperimentalModesSyncResult.FAILED)
        }

    suspend fun setExperimentalModesDirect(enabled: Boolean): Boolean =
        setExperimentalModesDirectWithResult(enabled) == ExperimentalModesSyncResult.SYNCED

    /**
     * Tries a dedicated `/api/motor/disable` endpoint first (if supported by daemon),
     * then falls back to `/api/mock/ble-event` `emergency_stop`.
     */
    private suspend fun postEmergencyDisableHttp(client: OkHttpClient): Boolean = withContext(Dispatchers.IO) {
        val base = safeLoopbackBaseUrl()
        val dedicatedOk = runCatching {
            val req = Request.Builder()
                .url("$base/api/motor/disable")
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (dedicatedOk) return@withContext true

        runCatching {
            val body = SwonalJson.encodeToString(buildJsonObject { put("action", "emergency_stop") })
                .toRequestBody(jsonMediaType)
            val req = Request.Builder().url("$base/api/mock/ble-event").post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }
}
