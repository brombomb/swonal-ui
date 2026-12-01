package com.swonal.kiosk.net

import android.os.SystemClock
import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.db.ExerciseCatalog
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.countDirtySyncRows
import com.swonal.kiosk.engine.LocalAiCoachEngine
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.integrations.LocalHomeAssistantClient
import com.swonal.kiosk.model.*
import com.swonal.kiosk.music.LocalLanMusicProviders
import com.swonal.kiosk.music.LocalSpotifyController
import com.swonal.kiosk.social.LocalNostrSwocialEngine
import com.swonal.kiosk.util.PlaintextTestCipher
import com.swonal.kiosk.util.SecretCipher
import com.swonal.kiosk.util.WeightOffConfirmation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.round

data class KioskUiState(
    val syncMode: SyncMode = SyncMode.STANDALONE,
    val syncServerUrl: String = "",
    val syncConnected: Boolean = false,
    val pendingSyncCount: Int = 0,
    val lastSyncedAtMs: Long? = null,
    val syncError: String? = null,
    val localWebServerUrl: String = SwonalPreferences.DEFAULT_SERVER_URL,
    val serverUrl: String = SwonalPreferences.DEFAULT_SERVER_URL,
    val localDaemonUrl: String = SwonalPreferences.DEFAULT_DAEMON_URL,
    val wsConnected: Boolean = false,
    val daemonConnected: Boolean = false,
    val localFailSafeConnected: Boolean = false,
    val isMockMode: Boolean = false,
    /** Resistance range to offer: the daemon's configured one once /health reports it, else 5–200 lb. */
    val weightLimits: WeightLimits = WeightLimits.DEFAULT,
    val authRequired: Boolean = false,
    val authChecking: Boolean = false,
    val authError: String? = null,
    val users: List<User> = emptyList(),
    val exercises: List<Exercise> = emptyList(),
    /** True once [exercises] has been loaded from the engine (it may be empty after that). */
    val exercisesLoaded: Boolean = false,
    val templates: List<WorkoutTemplate> = emptyList(),
    val sessionState: SharedSessionState = SharedSessionState(),
    val activeExerciseId: String? = null,
    val activeTemplateName: String? = null,
    val routineSteps: List<RoutineStep> = emptyList(),
    val currentStepIdx: Int = 0,
    val prs: List<PersonalRecord> = emptyList(),
    val overloadSuggestion: OverloadSuggestion? = null,
    val lastPrBanner: String? = null,
    val sessionPrHits: List<PrHit> = emptyList(),
    val safetyEvent: SafetyEvent? = null,
    val restSecondsRemaining: Int = 0,
    val showDemoPip: Boolean = true,
    /** Each lifter's default attachment (user id -> HANDLES / BAR / ROPE); absent = exercise's own. */
    val preferredAccessories: Map<String, String> = emptyMap(),
    val telemetryDisplayMode: TelemetryDisplayMode = TelemetryDisplayMode.ALWAYS,
    val soundMuted: Boolean = false,
    val developerMode: Boolean = false,
    val musicProviders: List<MusicProviderInfo> = emptyList(),
    val musicState: MusicPlaybackState = MusicPlaybackState(),
    val musicDevices: List<MusicDevice> = emptyList(),
    val musicPlaylists: List<MusicPlaylist> = emptyList(),
    val favoritePlaylistIds: Set<String> = emptySet(),
    val musicError: String? = null,
    val coachConfig: CoachConfig? = null,
    val coachReply: String? = null,
    val coachAction: CoachSuggestedAction? = null,
    val coachLoading: Boolean = false,
    val networkInfo: NetworkInfo? = null,
    val calibrationStatus: CalibrationStatus? = null,
    val haStatus: HomeAssistantStatus? = null,
    val recentSessions: List<WorkoutSession> = emptyList(),
    val statusToast: String? = null
) {
    val activeUser: User?
        get() = users.firstOrNull { it.id == sessionState.activeUserId } ?: users.firstOrNull()

    val partnerUser: User?
        get() {
            val activeId = activeUser?.id ?: return null
            val partnerId = sessionState.partnerUserIds.firstOrNull { it != activeId }
            return users.firstOrNull { it.id == partnerId } ?: users.firstOrNull { it.id != activeId }
        }

    val activeUnit: String
        get() = activeUser?.weightUnit ?: "LB"

    val activeThemeMode: String
        get() = activeUser?.themeMode ?: "dark"

    val activeAccentHex: String
        get() = activeUser?.accentColor ?: "#00F0FF"

    val preferredMusicProvider: String
        get() = activeUser?.preferredMusicProvider?.ifBlank { "spotify" } ?: "spotify"

    /** The active lifter's default attachment, or null to use each exercise's own. */
    val preferredAccessory: String?
        get() = activeUser?.id?.let { preferredAccessories[it] }

    /** The attachment the current exercise uses: routine item pick, then lifter default, then catalog. */
    val activeAccessory: String?
        get() = activeExercise?.let { accessoryFor(it, currentStep) }

    /**
     * The attachment [exercise] uses as [step] of the routine (or as a free lift when [step] is null)
     * for [userId], who defaults to the active lifter.
     */
    fun accessoryFor(exercise: Exercise, step: RoutineStep? = null, userId: String? = activeUser?.id): String =
        Accessories.resolve(exercise.accessory, step?.accessory, userId?.let { preferredAccessories[it] })

    val currentStep: RoutineStep?
        get() = routineSteps.getOrNull(currentStepIdx)

    val nextStep: RoutineStep?
        get() = routineSteps.getOrNull(currentStepIdx + 1)

    /**
     * Whether this state is on the same routine run and step as [other]: the same step list (by
     * identity, so restarting the same routine counts as a new run) and the same index.
     */
    fun isSameRoutineStepAs(other: KioskUiState): Boolean =
        routineSteps === other.routineSteps && currentStepIdx == other.currentStepIdx

    /**
     * Who lifts the next set: in Work-In, the partner the engine rotates to after this set
     * (same order as [com.swonal.kiosk.engine.LocalWorkoutEngine.logSet]); otherwise the active lifter.
     */
    val nextLifterId: String?
        get() {
            val ids = sessionState.partnerUserIds
            if (!sessionState.partnerModeEnabled || ids.size < 2) return activeUser?.id
            return ids[(sessionState.activePartnerIndex + 1) % ids.size]
        }

    /**
     * The attachment to switch to when a free lift of [exercise] rotates from [fromUserId] to
     * [toUserId], or null when it resolves the same for both, so an attachment picked by hand stays.
     */
    fun rotationAccessoryChange(exercise: Exercise, fromUserId: String, toUserId: String): String? {
        val before = accessoryFor(exercise, null, fromUserId)
        val after = accessoryFor(exercise, null, toUserId)
        return after.takeIf { it != before }
    }

    val activeExercise: Exercise?
        get() {
            val stepExId = currentStep?.exerciseId
            val targetId = stepExId ?: activeExerciseId
            // Never substitute another exercise for a missing/deleted one (e.g. a routine step whose
            // exercise was deleted, or a shared routine from another install): sets would be logged
            // against the wrong movement. Only fall back to the first exercise when nothing is selected.
            if (targetId != null) return exercises.firstOrNull { it.id == targetId }
            return exercises.firstOrNull()
        }

    /**
     * The exercise id the current routine step (or free-lift selection) points at when that exercise
     * isn't in the library, e.g. it was deleted or the routine came from another install. Null while
     * the library is still empty and hasn't loaded yet, or when the exercise exists. After a load, an
     * empty library still reports the id (e.g. the last exercise was removed).
     */
    val missingExerciseId: String?
        get() {
            if (exercises.isEmpty() && !exercisesLoaded) return null
            val targetId = currentStep?.exerciseId ?: activeExerciseId ?: return null
            return targetId.takeIf { id -> exercises.none { it.id == id } }
        }

    val nextExercise: Exercise?
        get() = nextStep?.let { step -> exercises.firstOrNull { it.id == step.exerciseId } }

    val activeExercisePr: PersonalRecord?
        get() = activeExercise?.let { ex -> prs.firstOrNull { it.exerciseId == ex.id } }

    val musicConfigured: Boolean
        get() = musicProviders.any { it.configured } || musicState.isConnected

    val isStandaloneMode: Boolean
        get() = syncMode == SyncMode.STANDALONE

    val isUsingLocalFailSafe: Boolean
        get() = syncMode == SyncMode.SERVER_SYNC && (!wsConnected || !daemonConnected) && localFailSafeConnected

    val hardwareConnected: Boolean
        get() = localFailSafeConnected || (wsConnected && daemonConnected)
}

/** Shown in the exercise header when [KioskUiState.missingExerciseId] is set. */
const val MISSING_EXERCISE_TITLE = "Exercise not found"
const val MISSING_EXERCISE_HINT = "This movement was deleted or isn't on this Tonal. Skip this step or edit the routine."
const val MISSING_EXERCISE_NOT_LOGGED = "Set not logged: this movement was deleted or isn't on this Tonal."
const val NO_EXERCISE_NOT_LOGGED = "Set not logged: select a movement first."

sealed interface KioskEffect {
    data class PlayCue(val cue: SwonalSoundEngine.Cue) : KioskEffect
    data class ShowWorkoutSummary(val session: WorkoutSession, val prHits: List<PrHit>) : KioskEffect
    data class ShowMessage(val message: String) : KioskEffect
    /** "Complete & Log Set" with nothing counted: ask how many reps to log (issue #16). */
    data class ConfirmReps(val suggestedReps: Int) : KioskEffect
    /** The set an open "No reps counted" prompt asks about has ended (logged elsewhere, workout ended): close it. */
    object DismissRepPrompt : KioskEffect
}

class SwonalRepository(
    val prefs: SwonalPreferences,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    val tlsConfig: SwonalTlsConfig? = null,
    apiClientOverride: SwonalApiClient? = null,
    localDaemonOverride: LocalDaemonFailSafeClient? = null,
    localDbPath: String? = null,
    private val seedCatalogJson: String? = null,
    secretCipherOverride: SecretCipher? = null,
    /** Built-in exercises: assets/catalog/exercises.json, copied from packages/catalog at build time. */
    private val exerciseCatalogJson: String? = null
) {
    private enum class TelemetrySource { NONE, SERVER, LOCAL }

    private val secretCipher: SecretCipher = secretCipherOverride ?: runCatching { prefs.secretCipher }.getOrElse { PlaintextTestCipher }

    val localDb: SwonalDatabase = SwonalDatabase(
        dbPath = localDbPath ?: ":memory:",
        cipher = secretCipher
    )

    val localAiCoach: LocalAiCoachEngine = LocalAiCoachEngine(localDb, secretCipher, tlsConfig)
    val localHaClient: LocalHomeAssistantClient = LocalHomeAssistantClient(localDb, secretCipher, tlsConfig)
    val localNostr: LocalNostrSwocialEngine = LocalNostrSwocialEngine(localDb, tlsConfig)

    private val _wsBroadcastFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val wsBroadcastFlow: SharedFlow<String> = _wsBroadcastFlow.asSharedFlow()

    @Volatile
    var syncPokeListener: (() -> Unit)? = null

    @Volatile
    var syncNowHandler: (suspend () -> Result<Unit>)? = null

    @Volatile
    var restoreFromServerHandler: (suspend () -> Result<Unit>)? = null

    suspend fun triggerSyncNow(): Result<Unit> {
        val handler = syncNowHandler
            ?: return Result.failure(IllegalStateException("Server sync is only active in Home/Cloud Server Sync mode"))
        return handler()
    }

    suspend fun restoreFromSyncServer(): Result<Unit> {
        val handler = restoreFromServerHandler
            ?: return Result.failure(IllegalStateException("Configure Home/Cloud Server Sync URL first"))
        return handler()
    }

    @Volatile
    var sessionCompletedListener: ((WorkoutSession) -> Unit)? = null

    @Volatile
    var sessionEventListener: ((String, JsonObject) -> Unit)? = null

    val localEngine: LocalWorkoutEngine = LocalWorkoutEngine(
        db = localDb,
        daemonSetWeight = { w, p, m -> setWeight(w, p, m, allowWhileEngaged = false) },
        daemonResetReps = {
            // A set logged through the engine ends the held set even while the kiosk is locked
            // (e.g. the companion logs it); only the board reset itself needs the unlocked kiosk.
            resetSetReps()
            resetBoardReps()
        },
        onSessionEvent = { evType, payload ->
            handleLocalSessionEvent(evType, payload)
            sessionEventListener?.invoke(evType, payload)
        },
        onSessionCompletedHook = { completed, wasActive ->
            // Completing the active workout (the companion through the embedded API) ends its set:
            // drop the held count and close any open rep prompt now. Completing some other session
            // leaves the current set alone. The engine says which it was: the UI state's copy of the
            // session state may already be cleared by now. The kiosk's own finish leaves the session
            // before completing it, so it arrives here as not active and resets in finishWorkoutInternal.
            if (wasActive) resetSetReps()
            handleLocalSessionCompleted(completed)
            sessionCompletedListener?.invoke(completed)
            notifyDirtySync()
        }
    )

    private fun handleLocalSessionEvent(evType: String, payload: JsonObject) {
        cloudSyncManager.forwardSessionEvent(evType, payload)
        scope.launch {
            runCatching { localHaClient.publishEvent(evType, payload) }
            runCatching { localHaClient.getStatus() }.onSuccess { ha ->
                _uiStateFlow.update { it.copy(haStatus = ha) }
            }
        }
    }

    private fun handleLocalSessionCompleted(completed: WorkoutSession) {
        val prLabels = _uiStateFlow.value.sessionPrHits.map {
            "${it.exerciseName}: ${round(it.oneRepMaxEst).toInt()} lb 1RM"
        }
        scope.launch {
            runCatching { localNostr.publishWorkout(completed, prLabels) }
            runCatching {
                localHaClient.publishEvent(
                    "workout_completed",
                    buildJsonObject {
                        put("sessionId", completed.id)
                        put("userId", completed.userId)
                        put("routineName", completed.template?.name ?: "Free Lift")
                        put("totalVolumeLb", round(completed.totalVolume).toInt())
                        put("setsCount", completed.setLogs.size)
                        put("prCount", prLabels.size)
                    }
                )
            }
            runCatching { localHaClient.getStatus() }.onSuccess { ha ->
                _uiStateFlow.update { it.copy(haStatus = ha) }
            }
        }
    }

    fun emitLocalBroadcast(type: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) {
        val obj = buildJsonObject {
            put("type", type)
            extra()
        }
        _wsBroadcastFlow.tryEmit(SwonalJson.encodeToString(obj))
    }

    fun emitRawLocalBroadcast(jsonText: String) {
        _wsBroadcastFlow.tryEmit(jsonText)
    }

    fun notifyDirtySync() {
        scope.launch {
            val dirty = runCatching { localDb.countDirtySyncRows() }.getOrDefault(0)
            _uiStateFlow.update { it.copy(pendingSyncCount = dirty) }
            syncPokeListener?.invoke()
        }
    }

    private val lastUiHeartbeatMs = AtomicLong(System.currentTimeMillis())
    private val uiActive = AtomicBoolean(true)

    fun isUiAliveForWatchdog(): Boolean {
        if (!uiActive.get() || _uiStateFlow.value.authRequired) return false
        return (System.currentTimeMillis() - lastUiHeartbeatMs.get()) < 1600L
    }

    fun markUiHeartbeat(isForeground: Boolean) {
        uiActive.set(isForeground)
        if (isForeground) {
            lastUiHeartbeatMs.set(System.currentTimeMillis())
        }
    }

    private val hasApiClientOverride = apiClientOverride != null

    val api: SwonalApiClient = apiClientOverride ?: SwonalApiClient(
        baseUrlProvider = { prefs.serverUrl },
        tokenProvider = { prefs.apiToken },
        sessionCookieStore = object : SwonalApiClient.SessionCookieStore {
            override fun getCookie(): String? = prefs.sessionCookie
            override fun saveCookie(cookieValue: String?) {
                prefs.sessionCookie = cookieValue
            }
        },
        tlsConfig = tlsConfig
    )

    val localDaemon: LocalDaemonFailSafeClient = localDaemonOverride ?: LocalDaemonFailSafeClient(
        daemonBaseUrlProvider = { prefs.localDaemonUrl },
        scope = scope,
        uiAliveCheck = { isUiAliveForWatchdog() }
    )

    val localSpotify: LocalSpotifyController = LocalSpotifyController(localDb, localDaemon, scope, tlsConfig)
    val localLanMusic: LocalLanMusicProviders = LocalLanMusicProviders(localDb, secretCipher, localHaClient, tlsConfig)

    val cloudSyncManager: com.swonal.kiosk.sync.CloudSyncManager = com.swonal.kiosk.sync.CloudSyncManager(
        db = localDb,
        engine = localEngine,
        prefs = prefs,
        scope = scope,
        tlsConfig = tlsConfig,
        onStatusUpdate = { connected, pending, lastMs, err ->
            _uiStateFlow.update {
                it.copy(
                    syncConnected = connected,
                    pendingSyncCount = pending,
                    lastSyncedAtMs = lastMs,
                    syncError = err
                )
            }
        },
        onDataPulled = {
            refreshAppState()
            syncMotorAccessoryAfterHydration()
        },
        onWorkoutQueued = { payload -> deliverSyncedQueuedWorkout(payload) }
    )

    init {
        syncPokeListener = { cloudSyncManager.requestDebouncedSync() }
        syncNowHandler = { cloudSyncManager.syncNow() }
        restoreFromServerHandler = { cloudSyncManager.restoreFromServer() }
    }

    suspend fun deliverSyncedQueuedWorkout(payload: QueuedWorkoutPayload) {
        localEngine.queueWorkout(payload)
        cloudSyncManager.requestDebouncedSync()
        emitLocalBroadcast("workout_queued") {
            put("workout", SwonalJson.encodeToJsonElement(QueuedWorkoutPayload.serializer(), payload))
        }
        _effectsFlow.tryEmit(KioskEffect.ShowMessage("Workout queued from Home Server: ${payload.templateName}"))
    }

    fun buildSpeakerPairingUrl(userId: String): String = localSpotify.buildSpeakerPkceUrl(userId)

    @Volatile
    var embeddedServerPort: Int = 53013
        private set

    fun latestTelemetryFrame(): TelemetryFrame = _telemetryFlow.value

    fun attachEmbeddedServer(port: Int, lanIps: List<String>) {
        embeddedServerPort = port
        val localUrl = "http://127.0.0.1:$port"
        _uiStateFlow.update { cur ->
            val primary = lanIps.firstOrNull()
            val curPublicOverride = cur.networkInfo?.publicUrlOverride
            val effectivePublic = curPublicOverride?.takeIf { it.isNotBlank() } ?: cur.networkInfo?.publicUrl
            cur.copy(
                localWebServerUrl = localUrl,
                networkInfo = NetworkInfo(
                    primaryIp = primary,
                    ips = lanIps,
                    port = port,
                    publicUrl = effectivePublic,
                    publicUrlOverride = curPublicOverride,
                    companionBaseUrl = effectivePublic?.trimEnd('/') ?: primary?.let { "http://$it:$port" }
                )
            )
        }
    }

    suspend fun getEffectiveNetworkInfo(): NetworkInfo {
        val ips = com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
        val publicOverride = runCatching { localDb.getSetting("public_url_override") }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val primary = ips.firstOrNull()
        val port = embeddedServerPort
        val info = NetworkInfo(
            primaryIp = primary,
            ips = ips,
            port = port,
            publicUrl = publicOverride,
            publicUrlOverride = publicOverride,
            companionBaseUrl = publicOverride?.trimEnd('/') ?: primary?.let { "http://$it:$port" }
        )
        _uiStateFlow.update { it.copy(networkInfo = info) }
        return info
    }

    private val _telemetryFlow = MutableStateFlow(TelemetryFrame())
    val telemetryFlow: StateFlow<TelemetryFrame> = _telemetryFlow.asStateFlow()

    private val _vbtFlow = MutableStateFlow(VbtMetrics())
    val vbtFlow: StateFlow<VbtMetrics> = _vbtFlow.asStateFlow()

    /**
     * Reps of the current set (COMPLETED REPS). Unlike the raw [TelemetryFrame.repCount] it is kept
     * after the weight turns off, when the V1 board zeroes its counter, until the set is logged.
     */
    private val _setRepCountFlow = MutableStateFlow(0)
    val setRepCountFlow: StateFlow<Int> = _setRepCountFlow.asStateFlow()

    private val initialCachedUsers: List<User> = runCatching {
        prefs.cachedUsersJson?.let { SwonalJson.decodeFromString<List<User>>(it) }
    }.getOrNull().orEmpty()

    private val initialCachedExercises: List<Exercise> = runCatching {
        prefs.cachedExercisesJson?.let { SwonalJson.decodeFromString<List<Exercise>>(it) }
    }.getOrNull().orEmpty()

    private val _uiStateFlow = MutableStateFlow(
        KioskUiState(
            syncMode = prefs.syncMode,
            syncServerUrl = prefs.syncServerUrl,
            serverUrl = prefs.serverUrl,
            localDaemonUrl = prefs.localDaemonUrl,
            authRequired = false,
            telemetryDisplayMode = prefs.telemetryDisplayMode,
            soundMuted = prefs.soundMuted,
            developerMode = prefs.developerMode,
            users = initialCachedUsers,
            exercises = initialCachedExercises,
            // Not a selection: [KioskUiState.activeExercise] already shows the first exercise while
            // nothing is selected, and the first refresh picks a default from the loaded library.
            activeExerciseId = null
        )
    )
    val uiStateFlow: StateFlow<KioskUiState> = _uiStateFlow.asStateFlow()

    private val _effectsFlow = MutableSharedFlow<KioskEffect>(extraBufferCapacity = 32)
    val effectsFlow: SharedFlow<KioskEffect> = _effectsFlow.asSharedFlow()

    private val telemetryLock = Any()
    private val vbtTracker = VbtTracker()
    private val setRepTracker = SetRepTracker()
    private var prevWeightEnabled = false
    private var prevRepCount = 0
    private var activeTelemetrySource = TelemetrySource.NONE
    private var lastAutoLoggedStepKey: String? = null

    /**
     * Holds automatic attachment changes until resistance is off and the Kiosk is unlocked
     * (see [applyMotorAccessory]); an explicit pick ([setAccessory]) replaces anything waiting.
     */
    private val motorAccessoryGate = MotorAccessoryGate(
        canSendNow = { !_uiStateFlow.value.authRequired && weightOffConfirmed(monotonicNowMs()) },
        send = ::sendAccessoryToMotor,
        isRouteOpen = ::isMotorRouteOpen,
        clockMs = { monotonicNowMs() }
    )

    /**
     * Whether telemetry shows resistance is off right now (see [MotorAccessoryGate.confirmsWeightOff]).
     * Each source publishes its frame before its timestamp, and this reads the timestamps first, so
     * a fresh timestamp read here always comes with a weight state at least that new.
     */
    private fun weightOffConfirmed(nowMs: Long, lastEngageRequestAtMs: Long = lastEnableTapMs.get()): Boolean {
        // A server frame between publishing its weight state and reconciling its attachment: the
        // timestamp still belongs to the previous frame, so "off" isn't confirmed for this one yet.
        if (reconcilingServerFrame) return false
        // The local link has just (re)connected and its first frame isn't reconciled: the daemon
        // may have restarted on HANDLES, and a fresh server frame can still describe it as it was
        // before (the server may not have reported the restart yet), while an engage would go out
        // on this new socket. Nothing is admitted until that first frame has run the restore check.
        if (localDaemon.isConnectionAwaitingFirstFrame()) return false
        // A local frame counts only while its connection is still open and that connection's first
        // frame has been reconciled: a frame from a socket that dropped (or one reopened before its
        // first frame, e.g. after a daemon restart on HANDLES) says nothing about the motor now.
        val localAtMs = if (localDaemon.hasReconciledCurrentConnection()) lastLocalTelemetryAtMs else 0L
        val lastFrameAtMs = maxOf(localAtMs, lastServerTelemetryAtMs)
        val engaged = isWeightCurrentlyEngaged()
        return MotorAccessoryGate.confirmsWeightOff(engaged, nowMs, lastFrameAtMs, lastEngageRequestAtMs)
    }

    /** Orders [setPreferredAccessory] calls: a save that reaches the lock after a newer one is dropped. */
    private val preferredAccessorySeq = AtomicLong(0L)
    private var preferredAccessorySavedSeq = 0L

    /** Keeps a default-accessory save from being overwritten by a read that started before it. */
    private val preferredAccessoryLock = Mutex()

    /** Set once the motor has been told the attachment resolved from the hydrated state. */
    private val motorAccessoryHydrated = AtomicBoolean(false)

    /** Orders [switchUser] calls, and holds the attachment from before the first of a quick chain. */
    private val switchUserSeq = AtomicLong(0L)
    private val switchUserMutex = Mutex()
    private val switchAccessoryLock = Any()
    private var switchStartAccessory: String? = null
    /** The routine step (exercise and index) when the chain began, to tell whether it moved on since. */
    private var switchStartStep: String? = null

    /**
     * Server link only (the local link does the same inside [LocalDaemonFailSafeClient]): set when
     * the server reports its daemon connected, so the next server frame shows whether the daemon
     * restarted on HANDLES; plus the attachment the last server frame reported, and when. All of it
     * is touched only on the server socket's reader thread, in message order.
     */
    @Volatile
    private var checkServerDaemonAccessory = false
    @Volatile
    private var serverLastSeenAccessory: String? = null

    private val started = AtomicBoolean(false)
    private val logSetInFlight = AtomicBoolean(false)
    private val lastEnableTapMs = AtomicLong(0L)

    /**
     * elapsedRealtime until which engaging is refused because Quick Preferences → Restart /
     * Shut Down is taking the device down. Every kiosk engage path (load dial, phone/Companion
     * through EmbeddedSwonalServer) goes through [toggleWeight], which checks this.
     * It expires by itself so a power command that never takes the device down can't keep
     * the motor locked out.
     */
    private val powerActionEngageBlockUntilMs = AtomicLong(0L)

    /**
     * True while the screen is asleep (Quick Preferences → Sleep or the inactivity timeout).
     * Weight is always off while asleep, so [toggleWeight] refuses to engage until a wake.
     */
    @Volatile
    private var engageBlockedWhileAsleep = false
    private val autoSelectedLibrespot = AtomicBoolean(false)

    @Volatile
    private var serverWs: WebSocket? = null
    @Volatile
    private var lastServerFrameAtMs: Long = 0L
    @Volatile
    private var lastServerTelemetryAtMs: Long = 0L
    /**
     * Held while a telemetry frame is published, its attachment reconciled and its timestamp
     * stamped, and while an engage is admitted and sent, so an engage never sees a frame halfway
     * through. Taken before the gate's lock (and telemetryLock), never while holding either.
     */
    private val frameAdmissionLock = Any()

    /** True while a server frame is published but its attachment report not yet reconciled. */
    @Volatile
    private var reconcilingServerFrame = false
    /** When the last frame arrived from the local daemon (monotonic, see monotonicNowMs), so the accessory gate knows it is current. */
    @Volatile
    private var lastLocalTelemetryAtMs: Long = 0L
    @Volatile
    private var wsReconnectJob: Job? = null
    @Volatile
    private var wsPingJob: Job? = null
    @Volatile
    private var restTimerJob: Job? = null
    @Volatile
    private var musicPollJob: Job? = null
    @Volatile
    private var prBannerJob: Job? = null
    @Volatile
    private var prevRestCountdown: Int = 0

    private val managedJobs = mutableListOf<Job>()

    /** Tests only: runs in [toggleWeight] after the first admission check, before the handoff. */
    @Volatile
    internal var afterEngageAdmissionCheckForTest: (() -> Unit)? = null

    /** Tests only: wraps the session-state mirror's update; call the argument to apply it. */
    @Volatile
    internal var sessionMirrorForTest: ((apply: () -> Unit) -> Unit)? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return

        // The daemon boots on HANDLES, whatever it was told before a restart: on each new local
        // connection, its first frame decides whether to send the attachment again.
        localDaemon.onTelemetryAccessory = { frame, firstOfConnection, previous ->
            if (firstOfConnection) motorAccessoryGate.restoreAfterReconnect(frame.accessory, previous)
            // Across a reconnect the change isn't another client's (e.g. a restart to HANDLES).
            motorAccessoryGate.noteReported(frame.accessory, if (firstOfConnection) null else previous)
        }
        localDaemon.start()

        synchronized(managedJobs) {
            managedJobs += scope.launch {
                localDaemon.connected.collect { connected ->
                    _uiStateFlow.update {
                        it.copy(
                            localFailSafeConnected = connected,
                            daemonConnected = if (it.syncMode == SyncMode.STANDALONE) connected else it.daemonConnected
                        )
                    }
                    if (connected) {
                        val health = localDaemon.fetchDirectHealth()
                        if (health != null) applyDaemonHealth(health)
                    }
                }
            }

            managedJobs += scope.launch {
                localDaemon.localTelemetry.collect { frame ->
                    lastLocalTelemetryAtMs = monotonicNowMs()
                    emitRawLocalBroadcast(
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
                                put("left_cable", SwonalJson.encodeToJsonElement(CableData.serializer(), frame.leftCable))
                                put("right_cable", SwonalJson.encodeToJsonElement(CableData.serializer(), frame.rightCable))
                                put("arm_positions", SwonalJson.encodeToJsonElement(ArmPositions.serializer(), frame.armPositions))
                            }
                        )
                    )
                    val ui = _uiStateFlow.value
                    val serverStalled = (monotonicNowMs() - lastServerTelemetryAtMs) > 500L
                    if (ui.syncMode == SyncMode.STANDALONE || !ui.wsConnected || !ui.daemonConnected || serverStalled) {
                        handleTelemetryFrame(frame, TelemetrySource.LOCAL)
                    }
                    cloudSyncManager.forwardTelemetry(frame)
                }
            }

            managedJobs += scope.launch {
                localDaemon.localSafety.collect { event ->
                    handleSafetyEvent(event)
                    emitLocalBroadcast("safety_event") {
                        put("reason", event.reason)
                        event.delta?.let { put("delta", it) }
                        put("timestamp", event.timestamp)
                    }
                }
            }

            managedJobs += scope.launch {
                localDaemon.localHandleEvents.collect { ev ->
                    emitLocalBroadcast("handle_event") {
                        put("action", ev.action)
                        put("source", ev.source)
                    }
                    when (ev.action) {
                        "spotify_next" -> refreshMusicNow()
                        "emergency_stop" -> disableWeight()
                    }
                }
            }

            managedJobs += scope.launch {
                localDaemon.localErrors.collect { errMsg ->
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(errMsg))
                }
            }

            managedJobs += scope.launch {
                localEngine.sessionStateFlow.collect { sState ->
                    // The engine's state now, not the value this collector was handed: that one can
                    // be older than a direct update made since (e.g. a routine start publishing its
                    // session), and applying it late would put a stale session back.
                    val apply = { _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) } }
                    sessionMirrorForTest?.invoke(apply) ?: apply()
                    emitRawLocalBroadcast(
                        SwonalJson.encodeToString(
                            buildJsonObject {
                                put("type", "session_state")
                                put("state", SwonalJson.encodeToJsonElement(SharedSessionState.serializer(), sState))
                            }
                        )
                    )
                }
            }
        }

        startRestTimerLoop()
        startMusicPollLoop()
        scope.launch { bootstrapAndConnect() }
    }

    fun stop() {
        started.set(false)
        synchronized(managedJobs) {
            managedJobs.forEach { it.cancel() }
            managedJobs.clear()
        }
        wsReconnectJob?.cancel()
        wsPingJob?.cancel()
        restTimerJob?.cancel()
        musicPollJob?.cancel()
        prBannerJob?.cancel()
        wsReconnectJob = null
        wsPingJob = null
        restTimerJob = null
        musicPollJob = null
        prBannerJob = null
        serverWs?.close(1000, "App stopping")
        serverWs = null
        cloudSyncManager.stop()
        localDaemon.stop()
        localDb.close()
    }

    @Volatile
    private var localDbInitialized = false

    fun updateSyncConfiguration(
        newSyncMode: SyncMode,
        newSyncServerUrl: String,
        newLocalDaemonUrl: String,
        newApiToken: String? = null,
        clearToken: Boolean = false
    ) {
        val oldSyncUrl = prefs.syncServerUrl
        val normalizedSync = newSyncServerUrl.trim().let {
            if (it.isEmpty()) "" else SwonalPreferences.normalizeBaseUrl(it, "")
        }
        val originChanged = !SwonalPreferences.sameOrigin(oldSyncUrl, normalizedSync)

        if (originChanged) {
            prefs.clearCredentials()
            api.clearCookies()
            prefs.lastKnownAuthEnabled = false
        }

        prefs.syncMode = newSyncMode
        prefs.syncServerUrl = normalizedSync
        prefs.localDaemonUrl = SwonalPreferences.normalizeLoopbackDaemonUrl(newLocalDaemonUrl)

        if (clearToken) {
            prefs.apiToken = null
        } else if (!newApiToken.isNullOrBlank()) {
            prefs.apiToken = newApiToken.trim()
        }

        _uiStateFlow.update {
            it.copy(
                syncMode = prefs.syncMode,
                syncServerUrl = prefs.syncServerUrl,
                serverUrl = prefs.serverUrl,
                localDaemonUrl = prefs.localDaemonUrl,
                wsConnected = false,
                syncConnected = false,
                authRequired = false,
                authError = null,
                syncError = null
            )
        }
        serverWs?.cancel()
        serverWs = null
        wsReconnectJob?.cancel()
        localDaemon.reconnectNow()
        scope.launch { bootstrapAndConnect() }
    }

    fun updateConnectionEndpoints(
        newServerUrl: String,
        newLocalDaemonUrl: String,
        newApiToken: String? = null,
        clearToken: Boolean = false
    ) {
        val trimmed = newServerUrl.trim()
        val parsed = runCatching {
            SwonalPreferences.normalizeBaseUrl(trimmed, "")
        }.getOrDefault("")
        val useServerSync = parsed.isNotBlank() && !SwonalPreferences.isLoopbackHost(
            parsed.removePrefix("http://").removePrefix("https://").substringBefore("/").substringBefore(":")
        )
        updateSyncConfiguration(
            newSyncMode = if (useServerSync) SyncMode.SERVER_SYNC else SyncMode.STANDALONE,
            newSyncServerUrl = if (useServerSync) parsed else "",
            newLocalDaemonUrl = newLocalDaemonUrl,
            newApiToken = newApiToken,
            clearToken = clearToken
        )
    }

    private suspend fun ensureLocalDatabaseReady() {
        if (localDbInitialized) return
        val seedJson = seedCatalogJson ?: "{}"
        val builtInExercises = exerciseCatalogJson?.let { json ->
            runCatching { ExerciseCatalog.parse(json).map { it.toExercise() } }
                .onFailure { t ->
                    runCatching { android.util.Log.e("SwonalRepo", "Exercise catalog unreadable: ${t.message}", t) }
                }
                .getOrNull()
        }
        localEngine.initialize(seedJson, includeDemoUsersAndRoutines = true, builtInExercises = builtInExercises)
        localDbInitialized = true
    }

    suspend fun bootstrapAndConnect() {
        _uiStateFlow.update { it.copy(authChecking = true) }

        // 1. Initialize & hydrate from local on-device SQLite immediately (<30ms, works 100% offline)
        runCatching { ensureLocalDatabaseReady() }
        val localAuth = runCatching {
            localEngine.getAuthStatus(isLoopbackClient = true, isSessionAuthenticated = false)
        }.getOrDefault(AuthStatus(enabled = false, authenticated = true))

        refreshAppState()
        refreshDaemonHealth()

        if (localAuth.enabled && !localAuth.authenticated) {
            _uiStateFlow.update { it.copy(authChecking = false, authRequired = true, authError = null) }
            return
        }

        _uiStateFlow.update {
            it.copy(
                authChecking = false,
                authRequired = false,
                authError = null,
                syncMode = prefs.syncMode,
                syncServerUrl = prefs.syncServerUrl,
                serverUrl = prefs.serverUrl
            )
        }

        syncMotorAccessoryAfterHydration()
        refreshAuxiliaryState()

        // 2. Start or stop optional background Home / Cloud Server sync without blocking offline lifting
        cloudSyncManager.startOrReconfigure()
        val externalSyncConfigured = prefs.syncMode == SyncMode.SERVER_SYNC && prefs.syncServerUrl.isNotBlank()
        if (externalSyncConfigured && hasApiClientOverride) {
            startServerWsLoop()
        }
    }

    fun submitPasscode(passcode: String) {
        scope.launch {
            _uiStateFlow.update { it.copy(authChecking = true, authError = null) }
            val localAuth = localEngine.getAuthStatus(isLoopbackClient = false, isSessionAuthenticated = false)
            if (localAuth.enabled) {
                localEngine.verifyPasscode(passcode, "kiosk")
                    .onSuccess { ok ->
                        if (ok) {
                            _uiStateFlow.update { it.copy(authChecking = false, authRequired = false, authError = null) }
                            refreshAppState()
                            syncMotorAccessoryAfterHydration()
                        } else {
                            _uiStateFlow.update {
                                it.copy(authChecking = false, authRequired = true, authError = "Invalid passcode")
                            }
                        }
                    }
                    .onFailure { err ->
                        _uiStateFlow.update {
                            it.copy(authChecking = false, authRequired = true, authError = err.message ?: "Too many attempts")
                        }
                    }
                return@launch
            }

            // Fallback to remote server auth if synced server requested passcode unlock
            runCatching { api.login(passcode) }
                .onSuccess {
                    _uiStateFlow.update { it.copy(authChecking = false, authRequired = false, authError = null) }
                    bootstrapAndConnect()
                }
                .onFailure { err ->
                    _uiStateFlow.update {
                        it.copy(
                            authChecking = false,
                            authRequired = true,
                            authError = err.message ?: "Invalid passcode"
                        )
                    }
                }
        }
    }

    suspend fun refreshAppState() {
        runCatching {
            ensureLocalDatabaseReady()
            val daemonOk = localDaemon.connected.value || _uiStateFlow.value.daemonConnected
            val state = localEngine.getAppState(daemonConnected = daemonOk)
            val current = _uiStateFlow.value
            // Keep a selection even when its exercise is gone from the library: swapping in another
            // one would log the next set against it. activeExercise is then null and the kiosk says
            // the movement is missing. Only pick a default when nothing is selected.
            val nextExId = current.activeExerciseId
                ?: state.sessionState.activeExerciseId
                ?: state.exercises.firstOrNull()?.id
            val dirty = runCatching { localDb.countDirtySyncRows() }.getOrDefault(0)
            _uiStateFlow.update {
                it.copy(
                    daemonConnected = daemonOk,
                    users = state.users,
                    exercises = state.exercises,
                    exercisesLoaded = true,
                    templates = state.templates,
                    sessionState = state.sessionState,
                    activeExerciseId = nextExId,
                    pendingSyncCount = dirty,
                    authRequired = false
                )
            }
            // Every lifter's default, so starting another lifter's routine or a partner rotation
            // resolves their attachment without waiting for them to become the active user first.
            loadPreferredAccessories(state.users.map { it.id })
            val activeUid = _uiStateFlow.value.activeUser?.id
            if (activeUid != null) {
                refreshUserScopedData(activeUid)
            }
            runCatching {
                if (state.users.isNotEmpty()) {
                    prefs.cachedUsersJson = SwonalJson.encodeToString(state.users)
                }
                if (state.exercises.isNotEmpty()) {
                    prefs.cachedExercisesJson = SwonalJson.encodeToString(state.exercises)
                }
            }
        }
    }

    private suspend fun refreshDaemonHealth() {
        val health = localDaemon.fetchDirectHealth()
            ?: runCatching {
                if (prefs.syncMode == SyncMode.SERVER_SYNC && prefs.syncServerUrl.isNotBlank()) api.getDaemonHealth() else null
            }.getOrNull()
        if (health != null) applyDaemonHealth(health)
    }

    private fun applyDaemonHealth(health: DaemonHealth) {
        val limits = WeightLimits.fromDaemon(health)
        val previous = _uiStateFlow.value.weightLimits
        _uiStateFlow.update { it.copy(isMockMode = health.mockMode, weightLimits = limits) }
        if (limits != previous) {
            // The overload pill was worked out against the old range
            val ui = _uiStateFlow.value
            val userId = ui.activeUser?.id
            val exerciseId = ui.activeExercise?.id
            if (userId != null && exerciseId != null) scope.launch { refreshOverload(userId, exerciseId) }
        }
    }

    private fun hasRemoteSync(): Boolean =
        prefs.syncMode == SyncMode.SERVER_SYNC && prefs.syncServerUrl.isNotBlank()

    private suspend fun fetchMusicStateForProvider(provider: String, userId: String): MusicPlaybackState {
        if (provider == "spotify") {
            return localSpotify.getPlaybackState(userId)
        }
        val lanState = localLanMusic.controlAction(provider, "state")
        if (lanState.isConnected) return lanState
        if (hasRemoteSync()) {
            return runCatching { api.getMusicState(provider, userId) }.getOrDefault(lanState)
        }
        return lanState
    }

    private suspend fun refreshAuxiliaryState() {
        val spotifyProvider = localSpotify.getProviderInfo()
        val lanSecondary = localLanMusic.getSecondaryProviders()
        var mergedProviders = listOf(spotifyProvider) + lanSecondary

        if (hasRemoteSync()) {
            runCatching { api.getMusicProviders() }.onSuccess { remoteProviders ->
                val remoteById = remoteProviders.associateBy { it.id }
                mergedProviders = mergedProviders.map { localInfo ->
                    val r = remoteById[localInfo.id]
                    if (r != null) {
                        localInfo.copy(
                            configured = localInfo.configured || r.configured,
                            capabilities = MusicProviderCapabilities(
                                supportsConnectDevices = localInfo.capabilities.supportsConnectDevices || r.capabilities.supportsConnectDevices,
                                supportsVolumeDucking = localInfo.capabilities.supportsVolumeDucking || r.capabilities.supportsVolumeDucking,
                                supportsPlaylists = localInfo.capabilities.supportsPlaylists || r.capabilities.supportsPlaylists
                            )
                        )
                    } else {
                        localInfo
                    }
                }
            }
            runCatching { api.getNetworkInfo() }.onSuccess { info ->
                _uiStateFlow.update { it.copy(networkInfo = info) }
            }
        }
        _uiStateFlow.update { it.copy(musicProviders = mergedProviders) }

        runCatching { localAiCoach.getPublicConfig() }.onSuccess { cfg ->
            _uiStateFlow.update { it.copy(coachConfig = cfg) }
        }
        runCatching { localHaClient.getStatus() }.onSuccess { ha ->
            _uiStateFlow.update { it.copy(haStatus = ha) }
        }
        runCatching { getEffectiveNetworkInfo() }

        val uid = _uiStateFlow.value.activeUser?.id
        if (uid != null) {
            refreshMusicAll(uid)
        }
    }

    private suspend fun refreshUserScopedData(userId: String) {
        runCatching { localEngine.getPrs(userId) }.onSuccess { prs ->
            if (_uiStateFlow.value.activeUser?.id == userId) {
                _uiStateFlow.update { it.copy(prs = prs) }
            }
        }
        runCatching { localEngine.getDemoPip(userId) }.onSuccess { enabled ->
            if (_uiStateFlow.value.activeUser?.id == userId) {
                _uiStateFlow.update { it.copy(showDemoPip = enabled) }
            }
        }
        loadPreferredAccessories(listOf(userId))
        runCatching { localEngine.listSessions(userId) }.onSuccess { sessions ->
            if (_uiStateFlow.value.activeUser?.id == userId) {
                _uiStateFlow.update { it.copy(recentSessions = sessions) }
            }
        }
        val exId = _uiStateFlow.value.activeExercise?.id
        if (exId != null) {
            refreshOverload(userId, exId)
        }
        refreshMusicAll(userId)
    }

    /** Reads each of [userIds]' saved default attachment into [KioskUiState.preferredAccessories]. */
    private suspend fun loadPreferredAccessories(userIds: Collection<String>) {
        preferredAccessoryLock.withLock {
            userIds.forEach { uid ->
                runCatching { localEngine.getPreferredAccessory(uid) }.onSuccess { acc ->
                    _uiStateFlow.update { it.copy(preferredAccessories = it.preferredAccessories.withEntry(uid, acc)) }
                }
            }
        }
    }

    private suspend fun refreshOverload(userId: String, exerciseId: String) {
        runCatching { localEngine.getOverloadSuggestion(userId, exerciseId, _uiStateFlow.value.weightLimits) }
            .onSuccess { sug ->
                if (_uiStateFlow.value.activeUser?.id == userId) {
                    _uiStateFlow.update { it.copy(overloadSuggestion = sug) }
                }
            }
            .onFailure {
                if (_uiStateFlow.value.activeUser?.id == userId) {
                    _uiStateFlow.update { it.copy(overloadSuggestion = null) }
                }
            }
    }

    fun refreshMusicNow() {
        scope.launch {
            val uid = _uiStateFlow.value.activeUser?.id ?: return@launch
            refreshMusicAll(uid)
        }
    }

    private suspend fun refreshMusicAll(userId: String) {
        val provider = _uiStateFlow.value.preferredMusicProvider
        runCatching { fetchMusicStateForProvider(provider, userId) }
            .onSuccess { st -> _uiStateFlow.update { it.copy(musicState = st, musicError = null) } }
            .onFailure { err ->
                if (err is ApiHttpException && err.statusCode == 401) {
                    _uiStateFlow.update { it.copy(musicState = it.musicState.copy(isConnected = false)) }
                }
            }

        if (provider == "spotify") {
            runCatching { localSpotify.getDevices(userId) }
                .onSuccess { devs ->
                    _uiStateFlow.update { it.copy(musicDevices = devs) }
                    val hasActive = devs.any { it.isActive } || !_uiStateFlow.value.musicState.activeDeviceId.isNullOrBlank()
                    val librespot = findLibrespotDevice(devs)
                    if (!hasActive && librespot != null && librespot.id != "tonal-gym-librespot" && autoSelectedLibrespot.compareAndSet(false, true)) {
                        runCatching { localSpotify.transferPlayback(userId, librespot.id) }
                            .onSuccess { st ->
                                _uiStateFlow.update {
                                    it.copy(
                                        musicState = st.copy(activeDeviceId = st.activeDeviceId ?: librespot.id),
                                        musicDevices = devs.map { d -> d.copy(isActive = d.id == librespot.id) }
                                    )
                                }
                            }
                    }
                }
            runCatching { localSpotify.getPlaylists(userId) }
                .onSuccess { pls -> _uiStateFlow.update { it.copy(musicPlaylists = pls) } }
        } else if (hasRemoteSync()) {
            runCatching { api.getMusicDevices(provider, userId) }
                .onSuccess { devs -> _uiStateFlow.update { it.copy(musicDevices = devs) } }
            runCatching { api.getMusicPlaylists(provider, userId) }
                .onSuccess { pls -> _uiStateFlow.update { it.copy(musicPlaylists = pls) } }
        } else {
            _uiStateFlow.update { it.copy(musicDevices = emptyList(), musicPlaylists = emptyList()) }
        }

        runCatching { localSpotify.getFavoritePlaylists(userId) }
            .onSuccess { favs -> _uiStateFlow.update { it.copy(favoritePlaylistIds = favs.toSet()) } }
    }

    fun refreshDiagnostics() {
        scope.launch {
            refreshDaemonHealth()
            val cal = localDaemon.getCalibrationDirect()
                ?: runCatching {
                    if (hasRemoteSync()) api.getCalibration() else null
                }.getOrNull()
            if (cal != null) {
                _uiStateFlow.update { it.copy(calibrationStatus = cal) }
            }
            runCatching { localHaClient.getStatus() }
                .onSuccess { ha -> _uiStateFlow.update { it.copy(haStatus = ha) } }
            runCatching { localAiCoach.getPublicConfig() }
                .onSuccess { cfg -> _uiStateFlow.update { it.copy(coachConfig = cfg) } }
            if (hasRemoteSync()) {
                runCatching { api.getHomeAssistantStatus() }
                    .onSuccess { remoteHa ->
                        _uiStateFlow.update { cur ->
                            val localHa = cur.haStatus
                            cur.copy(
                                haStatus = remoteHa.copy(
                                    webhookConfigured = remoteHa.webhookConfigured || (localHa?.webhookConfigured == true),
                                    recentEvents = (remoteHa.recentEvents + (localHa?.recentEvents.orEmpty())).take(15)
                                )
                            )
                        }
                    }
                runCatching { api.getNetworkInfo() }
                    .onSuccess { net -> _uiStateFlow.update { it.copy(networkInfo = net) } }
            }
            val uid = _uiStateFlow.value.activeUser?.id
            if (uid != null) {
                runCatching { localEngine.listSessions(uid) }
                    .onSuccess { sessions -> _uiStateFlow.update { it.copy(recentSessions = sessions) } }
            }
        }
    }

    // --- WebSocket Connection to server-app ---

    private fun startServerWsLoop() {
        wsReconnectJob?.cancel()
        wsReconnectJob = scope.launch(Dispatchers.IO) {
            var backoffMs = 1000L
            while (isActive && started.get()) {
                if (!_uiStateFlow.value.wsConnected && serverWs == null && !_uiStateFlow.value.authRequired) {
                    openServerSocket()
                    backoffMs = (backoffMs * 2).coerceAtMost(8000L)
                } else {
                    backoffMs = 1000L
                }
                delay(backoffMs)
            }
        }
    }

    private fun openServerSocket() {
        val wsUrl = SwonalPreferences.toWebSocketUrl(prefs.serverUrl)
        val reqBuilder = Request.Builder().url(wsUrl)
        api.buildAuthHeaders(reqBuilder, prefs.serverUrl)
        serverWs = api.okHttpClient.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                lastServerFrameAtMs = System.currentTimeMillis()
                _uiStateFlow.update { it.copy(wsConnected = true) }
                startServerPingLoop()
                scope.launch {
                    refreshAppState()
                    refreshDaemonHealth()
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                lastServerFrameAtMs = System.currentTimeMillis()
                val msg = WsMessageParser.parse(text) ?: return
                handleServerWsMessage(msg)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (serverWs === ws) {
                    serverWs = null
                    wsPingJob?.cancel()
                    if (code == 4401) prefs.lastKnownAuthEnabled = true
                    _uiStateFlow.update {
                        it.copy(
                            wsConnected = false,
                            authRequired = if (code == 4401) true else it.authRequired
                        )
                    }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                android.util.Log.e("SwonalRepo", "WebSocket failure on ${prefs.serverUrl}: ${t.javaClass.name}: ${t.message}", t)
                if (serverWs === ws) {
                    serverWs = null
                    wsPingJob?.cancel()
                    _uiStateFlow.update { it.copy(wsConnected = false) }
                }
            }
        })
    }

    private fun startServerPingLoop() {
        wsPingJob?.cancel()
        wsPingJob = scope.launch(Dispatchers.IO) {
            while (isActive && _uiStateFlow.value.wsConnected) {
                val now = System.currentTimeMillis()
                // Cancel half-open server socket within 2.5s so local fail-safe takes over immediately
                if (lastServerFrameAtMs > 0L && now - lastServerFrameAtMs > 2500L) {
                    serverWs?.cancel()
                    serverWs = null
                    _uiStateFlow.update { it.copy(wsConnected = false) }
                    break
                }
                if (isUiAliveForWatchdog()) {
                    sendWs(buildJsonObject { put("type", "ping") })
                }
                delay(1500L)
            }
        }
    }

    private fun sendWs(payload: JsonObject): Boolean {
        if (!_uiStateFlow.value.wsConnected) return false
        val ws = serverWs ?: return false
        return ws.send(SwonalJson.encodeToString(payload))
    }

    private fun canSendMotorViaServer(): Boolean =
        _uiStateFlow.value.wsConnected && _uiStateFlow.value.daemonConnected && serverWs != null

    private fun handleServerWsMessage(msg: WsInboundMessage) {
        when (msg) {
            WsInboundMessage.Pong -> Unit
            is WsInboundMessage.DaemonStatus -> {
                // Under the frame admission lock, so an engage either finished before this status or
                // sees its effect: frames from before it no longer count as fresh, and on a connect
                // nothing is admitted on server telemetry until a frame from after it is reconciled.
                synchronized(frameAdmissionLock) {
                    lastServerTelemetryAtMs = 0L
                    _uiStateFlow.update { it.copy(daemonConnected = msg.connected) }
                    if (msg.connected) {
                        // Sent when our socket connects and when the server's daemon comes back. Either
                        // way the daemon may have restarted on HANDLES meanwhile (even if we never saw
                        // it go down), so check the next frame from the server.
                        checkServerDaemonAccessory = true
                    }
                }
                if (msg.connected) scope.launch { refreshDaemonHealth() }
            }
            is WsInboundMessage.Telemetry -> {
                // Publishes the frame's weight state, reconciles its attachment (so a restore sees
                // that state, and another client's change can cancel a held one), then stamps
                // lastServerTelemetryAtMs (only then can an engage accept this frame) and flushes.
                // A frame the server replays from its cache is only shown: it may predate a daemon
                // restart, so it neither settles the reconnect check nor counts as fresh.
                if (msg.frame.snapshot) {
                    handleTelemetryFrame(msg.frame, TelemetrySource.SERVER, live = false)
                } else {
                    handleTelemetryFrame(msg.frame, TelemetrySource.SERVER) { noteServerDaemonAccessory(msg.frame) }
                }
            }
            is WsInboundMessage.SessionStateUpdate -> {
                val prevUser = _uiStateFlow.value.sessionState.activeUserId
                _uiStateFlow.update { st ->
                    val syncedEx = if (st.routineSteps.isEmpty() && !msg.state.activeExerciseId.isNullOrBlank()) {
                        msg.state.activeExerciseId
                    } else {
                        st.activeExerciseId
                    }
                    st.copy(sessionState = msg.state, activeExerciseId = syncedEx)
                }
                if (msg.state.activeUserId.isNotBlank() && msg.state.activeUserId != prevUser) {
                    scope.launch { refreshUserScopedData(msg.state.activeUserId) }
                }
            }
            is WsInboundMessage.WorkoutQueued -> {
                _uiStateFlow.update {
                    it.copy(sessionState = it.sessionState.copy(queuedWorkout = msg.workout))
                }
            }
            is WsInboundMessage.Safety -> handleSafetyEvent(msg.event)
            is WsInboundMessage.Handle -> {
                if (msg.event.action == "spotify_next") {
                    refreshMusicNow()
                }
            }
            is WsInboundMessage.ServerError -> {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg.message))
            }
            is WsInboundMessage.SetLogged -> {
                val current = _uiStateFlow.value
                if (SetRepTracker.isLoggedForCurrentSet(
                        msg.setLog.sessionId, msg.setLog.exerciseId,
                        current.sessionState.activeSessionId, current.activeExercise?.id
                    )
                ) {
                    // Another client logged the current set: its held reps are used up.
                    resetSetReps()
                }
                val uid = _uiStateFlow.value.activeUser?.id
                if (uid != null) {
                    scope.launch {
                        runCatching { api.getPrs(uid) }.onSuccess { prs ->
                            if (_uiStateFlow.value.activeUser?.id == uid) {
                                _uiStateFlow.update { it.copy(prs = prs) }
                            }
                        }
                    }
                }
            }
            is WsInboundMessage.PartnerRotated -> {
                scope.launch { refreshAppState() }
            }
            is WsInboundMessage.MusicUpdated -> refreshMusicNow()
            WsInboundMessage.UsersUpdated,
            WsInboundMessage.TemplatesUpdated,
            WsInboundMessage.ExercisesUpdated -> {
                scope.launch {
                    refreshAppState()
                    // Retries the first attachment send if nothing resolved before this data arrived.
                    syncMotorAccessoryAfterHydration()
                }
            }
            is WsInboundMessage.UserUpdated -> {
                _uiStateFlow.update { state ->
                    val updated = state.users.map { if (it.id == msg.user.id) msg.user else it }
                    state.copy(users = updated)
                }
            }
            is WsInboundMessage.DemoPipUpdated -> {
                if (msg.userId == _uiStateFlow.value.activeUser?.id) {
                    _uiStateFlow.update { it.copy(showDemoPip = msg.enabled) }
                }
            }
            is WsInboundMessage.Unknown -> Unit
        }
    }

    /** For tests: handle one local daemon frame on the caller's thread, as the local telemetry collector does. */
    internal fun handleLocalTelemetryFrame(frame: TelemetryFrame) = handleTelemetryFrame(frame, TelemetrySource.LOCAL)

    /**
     * [live] false: a server frame replayed from the server's cache. It is shown, but plays no cues,
     * isn't reconciled and doesn't stamp lastServerTelemetryAtMs, so nothing is admitted on it.
     */
    private fun handleTelemetryFrame(
        frame: TelemetryFrame,
        source: TelemetrySource,
        live: Boolean = true,
        beforeFlush: (() -> Unit)? = null
    ) {
        synchronized(frameAdmissionLock) { handleTelemetryFrameLocked(frame, source, live, beforeFlush) }
    }

    private fun handleTelemetryFrameLocked(
        frame: TelemetryFrame,
        source: TelemetrySource,
        live: Boolean,
        beforeFlush: (() -> Unit)?
    ) {
        var shouldAutoLogReps: Int? = null
        var shouldAutoLogClaim: SetClaim? = null

        synchronized(telemetryLock) {
            val sourceSwitched = (activeTelemetrySource != TelemetrySource.NONE && activeTelemetrySource != source)
            activeTelemetrySource = source

            val wasEnabled = prevWeightEnabled
            val oldReps = prevRepCount

            // Set before the frame's weight state is visible, cleared once its timestamp is stamped.
            if (source == TelemetrySource.SERVER && live) reconcilingServerFrame = true

            // Before _telemetryFlow so collectors of either flow see this frame's set count. A frame
            // the server replays from its cache (not [live]) can be the startup default or out of
            // date, so it never counts reps for the current set.
            val ui = _uiStateFlow.value
            val setReps = if (live) setRepTracker.onFrame(frame.repCount, setKeyOf(ui)) else setRepTracker.setReps
            _setRepCountFlow.value = setReps
            _telemetryFlow.value = frame
            _vbtFlow.value = vbtTracker.update(frame)

            // Suppress edge-triggered cues & auto-log when transitioning between server WS & local fail-safe
            // so a stale cached frame on reconnect can never jump resistance mid-lift.
            if (!sourceSwitched && live) {
                if (!wasEnabled && frame.weightEnabled) {
                    _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.WEIGHT_ENGAGE))
                } else if (wasEnabled && !frame.weightEnabled) {
                    _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.WEIGHT_DISENGAGE))
                    val step = ui.currentStep
                    val stepKey = "${ui.sessionState.activeSessionId}:${ui.currentStepIdx}:${step?.exerciseId}"
                    // The V1 board already reads 0 in this disengage frame: use the held set count.
                    val autoReps = step?.let { SetRepTracker.autoLogReps(setReps, it.targetReps) }
                    if (autoReps != null && stepKey != lastAutoLoggedStepKey) {
                        lastAutoLoggedStepKey = stepKey
                        shouldAutoLogReps = autoReps
                        shouldAutoLogClaim = SetClaim(setRepTracker.generation, ui.sessionState.activeSessionId)
                    }
                }
                if (frame.repCount > oldReps) {
                    _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.REP_COMPLETE))
                }
            }

            if (live) {
                prevWeightEnabled = frame.weightEnabled
                prevRepCount = frame.repCount
            }
        }
        if (!live) return

        // The frame's attachment report is reconciled before its timestamp is stamped, so an engage
        // (which needs a fresh timestamp) can't accept this frame's "off" before then; the weight
        // state was published above, so a restore here already sees it.
        try {
            beforeFlush?.invoke()
        } finally {
            if (source == TelemetrySource.SERVER) {
                lastServerTelemetryAtMs = monotonicNowMs()
                reconcilingServerFrame = false
            }
        }
        if (!frame.weightEnabled) flushPendingMotorAccessory()

        val repsToLog = shouldAutoLogReps
        val claimToLog = shouldAutoLogClaim
        if (repsToLog != null && claimToLog != null) {
            // Bound to the set and workout the reps were counted in: either can change before this runs.
            scope.launch {
                logCompletedSetInternal(
                    repsToLog,
                    claim = claimToLog,
                    setChangedMessage = "The set changed before it was auto-logged. Nothing was logged."
                )
            }
        }
    }

    /** A change of user, routine step or exercise starts a new set for [setRepTracker]. */
    private fun setKeyOf(ui: KioskUiState): String =
        SetRepTracker.setKeyOf(ui.activeUser?.id, ui.currentStepIdx, ui.activeExerciseId)

    /**
     * The set a queued log is for: the tracker's [SetRepTracker.generation] and the workout session
     * when it was queued. The log runs only if both still match (see [logCompletedSetInternal]).
     */
    private data class SetClaim(val generation: Long, val sessionId: String?)

    /** The current set's held count, and the claim a log queued for it now carries. */
    private data class CurrentSet(val reps: Int, val claim: SetClaim)

    /**
     * Apply a change of user, routine step or exercise to the held count now instead of on the next
     * telemetry frame, so a log never reads the previous set's count (see [SetRepTracker.onSetKey]).
     */
    private fun syncSetRepKey(ui: KioskUiState = _uiStateFlow.value): CurrentSet =
        synchronized(telemetryLock) {
            val reps = setRepTracker.onSetKey(setKeyOf(ui))
            _setRepCountFlow.value = reps
            CurrentSet(reps, SetClaim(setRepTracker.generation, ui.sessionState.activeSessionId))
        }

    /** Start the next set's rep count at 0 (set logged, reps reset, workout ended). */
    private fun resetSetReps() {
        val openPrompt = synchronized(telemetryLock) {
            setRepTracker.reset()
            _setRepCountFlow.value = setRepTracker.setReps
            // The set an open "No reps counted" prompt asks about is used up too (e.g. logged from the companion).
            repConfirmTarget.also { repConfirmTarget = null }
        }
        // Close it on screen too: it is modal and covers WEIGHT OFF.
        if (openPrompt != null) _effectsFlow.tryEmit(KioskEffect.DismissRepPrompt)
    }

    /** Whether [claim] still names the current set: same generation, and the same workout. */
    private fun isClaimCurrent(claim: SetClaim, activeSessionId: String?): Boolean =
        synchronized(telemetryLock) { setRepTracker.generation == claim.generation } &&
            SetRepTracker.isSameWorkout(claim.sessionId, activeSessionId)

    private fun handleSafetyEvent(event: SafetyEvent) {
        _uiStateFlow.update { it.copy(safetyEvent = event) }
        _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.SAFETY_CUTOUT))
        duckMusicForCue(1800)
    }

    private fun startRestTimerLoop() {
        restTimerJob?.cancel()
        restTimerJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                val endsAt = _uiStateFlow.value.sessionState.restTimerEndsAt
                val remaining = if (endsAt != null) {
                    val diff = endsAt - System.currentTimeMillis()
                    if (diff > 0L) ceil(diff / 1000.0).toInt() else 0
                } else {
                    0
                }
                if (endsAt == null) {
                    prevRestCountdown = 0
                }
                if (remaining != _uiStateFlow.value.restSecondsRemaining) {
                    _uiStateFlow.update { it.copy(restSecondsRemaining = remaining) }
                    if (remaining in 1..3 && remaining < prevRestCountdown) {
                        _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.COUNTDOWN_TICK))
                    } else if (remaining == 0 && prevRestCountdown > 0 && endsAt != null) {
                        _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.COUNTDOWN_FINAL))
                        localEngine.setRestTimer(null)
                        sendWs(buildJsonObject { put("type", "skip_rest_timer") })
                    }
                    prevRestCountdown = remaining
                }
                delay(250L)
            }
        }
    }

    private fun startMusicPollLoop() {
        musicPollJob?.cancel()
        musicPollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(2000L)
                val ui = _uiStateFlow.value
                val uid = ui.activeUser?.id
                if (uiActive.get() && !ui.authRequired && uid != null && ui.musicState.isPlaying) {
                    runCatching { fetchMusicStateForProvider(ui.preferredMusicProvider, uid) }
                        .onSuccess { st -> _uiStateFlow.update { it.copy(musicState = st) } }
                }
            }
        }
    }

    // --- Safety-Critical Motor Commands (with Phase 3 Local Fail-Safe Fast Path) ---

    fun isWeightCurrentlyEngaged(): Boolean {
        // The local client keeps its last frame after the socket drops. A weight-on frame from a
        // link that has gone quiet isn't current state, so it only counts while it is fresh. With
        // no fresh frame from either link, weightOffConfirmed still can't confirm "off", so
        // attachment changes and engaging stay held.
        val localFresh = (monotonicNowMs() - lastLocalTelemetryAtMs) in 0L..MotorAccessoryGate.TELEMETRY_FRESH_MS ||
            localDaemon.isLastTelemetryFresh(MotorAccessoryGate.TELEMETRY_FRESH_MS)
        return _telemetryFlow.value.weightEnabled ||
            (localFresh && localDaemon.lastLocalTelemetry.value?.weightEnabled == true)
    }

    /**
     * Whether live telemetry shows the weight off. Stricter than `!isWeightCurrentlyEngaged()`: a
     * frame must have arrived from a source that is still connected (the local daemon socket, or
     * server telemetry within [TELEMETRY_LIVE_MS]). Before any telemetry the default frame also
     * reads "off", which says nothing about the motor.
     */
    fun isWeightConfirmedOff(): Boolean {
        val ui = _uiStateFlow.value
        val localLive = localDaemon.connected.value && localDaemon.lastLocalTelemetry.value != null
        // Same clock as the stamp (monotonicNowMs); 0 means no live server frame since the last daemon_status.
        val serverAtMs = lastServerTelemetryAtMs
        val serverLive = ui.wsConnected && ui.daemonConnected && serverAtMs > 0L &&
            (monotonicNowMs() - serverAtMs) in 0L until TELEMETRY_LIVE_MS
        return (localLive || serverLive) && !isWeightCurrentlyEngaged()
    }

    /**
     * Explicit idempotent engage/disengage:
     * - If either server or local telemetry reports engaged -> ALWAYS disengage immediately (zero debounce)
     * - If idle -> requires unlocked auth, acknowledged safetyEvent, and 350ms enable debounce, then sends `enable_weight`
     */
    fun toggleWeight() {
        if (isWeightCurrentlyEngaged()) {
            disableWeight()
            return
        }
        // A second touch within 350 ms of an engage is a bounce of the same tap, not a new one.
        val now = monotonicNowMs()
        val prevTap = lastEnableTapMs.get()
        if (prevTap > 0L && now - prevTap < 350L) return
        // Engage only when telemetry shows the weight is off: an earlier enable that may still be
        // landing, or missing or stale telemetry, means the motor's state is unknown. Then this tap
        // turns weight off (always safe, so ahead of the lock and safety-banner checks) instead,
        // and no attachment change goes out with it.
        if (!weightOffConfirmed(now)) {
            disableWeight()
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Waiting for the motor's status, so weight stays off. Try again in a moment."))
            return
        }

        if (isEngageBlockedForPowerAction()) {
            val message = if (com.swonal.kiosk.util.DevicePower.lockedUntilReboot.get()) {
                com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE
            } else {
                "Tonal is restarting or shutting down"
            }
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(message))
            return
        }
        if (engageBlockedWhileAsleep) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Tonal is asleep. Tap the screen to wake it, then engage weight."))
            return
        }

        val ui = _uiStateFlow.value
        if (ui.authRequired) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Unlock Swonal before engaging weight"))
            return
        }
        if (ui.safetyEvent != null) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Acknowledge safety cutout banner before re-engaging"))
            return
        }

        // Monotonic, like the telemetry timestamps the accessory gate compares this with: a wall-clock
        // step back can't make the debounce or the gate's "frame after the engage" check stick.
        lastEnableTapMs.set(now)

        // A held attachment change goes out first, then the enable, both on ONE connection and
        // inside the gate's lock, so no automatic change can slip in between and the set never
        // starts on the attachment the motor had before. If this Kiosk's last change hasn't been
        // shown arriving yet, that connection is the one to use (the gate passes it), so the enable
        // can't overtake it. Both sends only queue on a socket, so nothing blocks under the lock.
        // Weight-off is checked again here, under the gate's lock, right before the sends: a frame
        // showing weight on may have arrived since the check above.
        var weightNowUnknown = false
        afterEngageAdmissionCheckForTest?.invoke()
        val engaged = synchronized(frameAdmissionLock) { motorAccessoryGate.engageAfterFlush { held, route ->
            // The socket is picked first and the checks apply to it: a local connection that opened
            // after the check above (onOpen doesn't take frameAdmissionLock) must have reconciled its
            // first frame, so the daemon's HANDLES restore is in [held] ahead of the enable.
            val ws = pickMotorSocket(route)
            val unreconciledLocal = ws != null && ws === localDaemon.currentSocket() && !localDaemon.isReconciled(ws)
            // Against the engage before this one: this tap was just recorded as an engage request.
            if (unreconciledLocal || !weightOffConfirmed(monotonicNowMs(), prevTap)) {
                weightNowUnknown = true
                MotorAccessoryGate.Handoff.NOT_SENT
            } else {
                engageHandoff(held, ws)
            }
        } }
        if (weightNowUnknown) {
            disableWeight()
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Waiting for the motor's status, so weight stays off. Try again in a moment."))
            return
        }
        if (!engaged) {
            val stranded = motorAccessoryGate.stranded
            val msg = if (stranded != null) {
                // Its connection closed before telemetry showed it; it may still land, so don't
                // start a set until it shows up or the lifter picks again.
                "The ${stranded.lowercase(Locale.US).replace('_', ' ')} change may not have reached the motor. Pick the attachment again, then engage."
            } else {
                "Unable to reach the motor to engage. Try again."
            }
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
        }
    }

    /**
     * Sends [held] (if any) and then `enable_weight` on [ws], the one socket [pickMotorSocket] chose
     * (the gate's route if it gave one, else the local link, else the server). Reports what went out
     * (see [MotorAccessoryGate.Handoff]).
     */
    private fun engageHandoff(held: String?, ws: WebSocket?): MotorAccessoryGate.Handoff {
        if (ws == null) return MotorAccessoryGate.Handoff.NOT_SENT
        val viaLocal = ws === localDaemon.currentSocket()
        if (held != null && !sendAccessoryOn(ws, viaLocal, held)) return MotorAccessoryGate.Handoff.NOT_SENT
        val enabled = if (viaLocal) {
            localDaemon.enableWeightOn(ws)
        } else {
            ws.send(SwonalJson.encodeToString(buildJsonObject { put("type", "enable_weight") }))
        }
        return MotorAccessoryGate.Handoff(ws, attachmentSent = held != null, enableSent = enabled)
    }

    /** [route] if it's still an open connection to the daemon (else null), or any: local first. */
    private fun pickMotorSocket(route: Any?): WebSocket? {
        val local = localDaemon.currentSocket()
        val server = serverWs?.takeIf { canSendMotorViaServer() }
        if (route != null) return (route as? WebSocket)?.takeIf { it === local || it === server }
        return local ?: server
    }

    private fun isMotorRouteOpen(route: Any): Boolean =
        route === localDaemon.currentSocket() || (route === serverWs && canSendMotorViaServer())

    private fun sendAccessoryOn(ws: WebSocket, viaLocal: Boolean, accessory: String): Boolean =
        if (viaLocal) {
            localDaemon.setAccessoryOn(ws, accessory)
        } else {
            ws.send(
                SwonalJson.encodeToString(
                    buildJsonObject {
                        put("type", "set_accessory")
                        put("accessory", accessory)
                    }
                )
            )
        }

    /** Always allowed (even while locked or backgrounded): disengages via local fail-safe + server WS in parallel. */
    fun disableWeight() {
        // Queue it on the local socket now, so a command sent right after (e.g. a web client's
        // disable_weight then set_accessory) reaches the daemon after the disable, not before.
        localDaemon.disableWeightDirect()
        scope.launch(Dispatchers.IO) {
            localDaemon.emergencyDisableWeight()
        }
        sendWs(buildJsonObject { put("type", "disable_weight") })
    }

    fun setWeightEnabled(enabled: Boolean) {
        if (!enabled) {
            disableWeight()
            return
        }
        if (!isUiAliveForWatchdog()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Cannot engage motor while Kiosk UI is inactive or locked"))
            return
        }
        if (!isWeightCurrentlyEngaged()) {
            toggleWeight()
        }
    }

    /**
     * Refuse kiosk engage requests until [clearPowerActionEngageBlock] or
     * [blockEngageForPowerAction] replaces it. Held while a restart / shut down confirms weight
     * is off (bounded by that confirmation's own timeout).
     */
    fun holdEngageBlockForPowerAction() {
        powerActionEngageBlockUntilMs.set(Long.MAX_VALUE)
    }

    /** Refuse kiosk engage requests for [durationMs] while the device goes down. */
    fun blockEngageForPowerAction(durationMs: Long = POWER_ACTION_ENGAGE_BLOCK_MS) {
        powerActionEngageBlockUntilMs.set(monotonicNowMs() + durationMs)
    }

    fun clearPowerActionEngageBlock() {
        powerActionEngageBlockUntilMs.set(0L)
    }

    fun setEngageBlockedWhileAsleep(blocked: Boolean) {
        engageBlockedWhileAsleep = blocked
    }

    fun isEngageBlockedForPowerAction(): Boolean {
        val until = powerActionEngageBlockUntilMs.get()
        return until > 0L && (until == Long.MAX_VALUE || monotonicNowMs() < until)
    }

    /**
     * Disengages, then waits up to [timeoutMs] for telemetry from this Tonal's own daemon,
     * received *after* the request, to report weight off (see [WeightOffConfirmation]). Unlike
     * [disableWeightAndAwait], neither a successful send nor a cached / default "off" frame counts
     * as proof, and server-relayed frames never do. Fails with
     * [WeightOffConfirmation.Result.NO_RESPONSE] if the local daemon didn't acknowledge the request.
     */
    suspend fun disableWeightAndConfirmOff(timeoutMs: Long = 3_000L): WeightOffConfirmation.Result {
        // Best effort only: the server may not be connected to this Tonal's daemon.
        sendWs(buildJsonObject { put("type", "disable_weight") })
        val localSent = localDaemon.disableWeightAcknowledged()
        // Baseline once the daemon has acknowledged applying the disable: only frames after it count.
        val localBefore = localDaemon.telemetrySnapshot().frames
        if (!localSent) {
            return if (isWeightCurrentlyEngaged()) {
                WeightOffConfirmation.Result.STILL_ENGAGED
            } else {
                WeightOffConfirmation.Result.NO_RESPONSE
            }
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val now = localDaemon.telemetrySnapshot()
            val result = WeightOffConfirmation.evaluate(
                newLocalFrames = now.frames - localBefore,
                consecutiveLocalOffFrames = now.offRun,
                engagedNow = isWeightCurrentlyEngaged(),
                timedOut = SystemClock.elapsedRealtime() >= deadline
            )
            if (result != null) return result
            delay(50L)
        }
    }

    suspend fun disableWeightAndAwait(): Boolean {
        sendWs(buildJsonObject { put("type", "disable_weight") })
        val localOk = localDaemon.emergencyDisableWeight()
        // Wait briefly for telemetry to confirm weight is off
        repeat(6) {
            if (!isWeightCurrentlyEngaged()) return true
            delay(50L)
        }
        return localOk || !isWeightCurrentlyEngaged()
    }

    fun setWeight(
        weightLb: Double,
        profileMode: String? = null,
        modifierPct: Int? = null,
        allowWhileEngaged: Boolean = true
    ) {
        if (_uiStateFlow.value.authRequired) return
        if (!allowWhileEngaged && isWeightCurrentlyEngaged()) return

        val current = _telemetryFlow.value
        val mode = profileMode ?: current.profileMode
        val rawMod = modifierPct ?: current.modifierPct
        val effMod = Units.effectiveModifierPct(mode, rawMod)
        // Never send outside the daemon's range: it would refuse, after the optimistic update
        // below already showed the refused weight.
        val safeLb = Units.clampWeightForDynamicMode(weightLb, mode, effMod, _uiStateFlow.value.weightLimits)

        // Optimistic target update so rapid +/-5 taps accumulate without server RTT loss
        _telemetryFlow.update {
            it.copy(
                targetWeightLb = safeLb,
                profileMode = mode,
                modifierPct = effMod
            )
        }

        val sentLocal = if (localDaemon.connected.value) localDaemon.setWeightDirect(safeLb, mode, effMod) else false
        if (!sentLocal && canSendMotorViaServer()) {
            val payload = buildJsonObject {
                put("type", "set_weight")
                put("weight_lb", safeLb)
                put("profile", mode)
                put("modifier_pct", effMod)
            }
            sendWs(payload)
        }
    }

    fun stepWeight(deltaDisplay: Double) {
        if (_uiStateFlow.value.authRequired) return
        val current = _telemetryFlow.value
        val unit = _uiStateFlow.value.activeUnit
        val nextLb = Units.stepWeightLb(current.targetWeightLb, deltaDisplay, unit, _uiStateFlow.value.weightLimits)
        setWeight(nextLb, current.profileMode, current.modifierPct, allowWhileEngaged = true)
    }

    fun setDynamicMode(mode: String) {
        if (_uiStateFlow.value.authRequired) return
        val current = _telemetryFlow.value
        val norm = mode.lowercase(Locale.US)
        val targetPct = if (current.profileMode.equals(norm, ignoreCase = true) && current.modifierPct > 0) {
            Units.clampModifierPctForMode(norm, current.modifierPct)
        } else {
            Units.dynamicModeDefaultPct(norm)
        }
        setWeight(current.targetWeightLb, norm, targetPct, allowWhileEngaged = true)
    }

    fun stepModifierPct(deltaPct: Int) {
        if (_uiStateFlow.value.authRequired || deltaPct == 0) return
        val current = _telemetryFlow.value
        val norm = current.profileMode.lowercase(Locale.US)
        if (norm !in setOf("eccentric", "chains", "smart_flex")) return
        val bounded = Units.clampModifierPctForMode(norm, current.modifierPct + deltaPct)
        if (bounded == current.modifierPct) return
        if (deltaPct < 0 && bounded > current.modifierPct) return
        if (deltaPct > 0 && bounded < current.modifierPct) return
        setWeight(current.targetWeightLb, norm, bounded, allowWhileEngaged = true)
    }

    fun setModifierPct(pct: Int) {
        if (_uiStateFlow.value.authRequired) return
        val current = _telemetryFlow.value
        val norm = current.profileMode.lowercase(Locale.US)
        if (norm !in setOf("eccentric", "chains", "smart_flex")) return
        val bounded = Units.clampModifierPctForMode(norm, pct)
        setWeight(current.targetWeightLb, norm, bounded, allowWhileEngaged = true)
    }

    /**
     * The lifter picked an attachment: it replaces any change still waiting, and goes out at once
     * if resistance is off. A different attachment picked while resistance may be on turns the
     * weight off first (as the daemon itself would), and goes out once telemetry shows it off.
     */
    fun setAccessory(accessory: String) {
        if (_uiStateFlow.value.authRequired) return
        // A hand pick does the first-hydration send's job, so that send can't override it later.
        motorAccessoryHydrated.set(true)
        // Compared with what the motor reports: a pick of the attachment it already has changes nothing.
        val current = localDaemon.lastLocalTelemetry.value?.accessory ?: _telemetryFlow.value.accessory
        if (!weightOffConfirmed(monotonicNowMs()) && !accessory.equals(current, ignoreCase = true)) {
            disableWeight()
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Weight off to change attachments. ${accessory.lowercase(Locale.US).replace('_', ' ')} is set once it's released."))
        }
        motorAccessoryGate.sendNow(accessory)
    }

    /**
     * Runs under [motorAccessoryGate]'s lock, so it must stay non-blocking (sends only queue). Uses
     * [route] when the gate gives one (the connection of a change not yet shown arriving), else the
     * local link, else the server. Returns the socket that accepted it, or null; then the gate keeps
     * the change for the next idle frame.
     */
    private fun sendAccessoryToMotor(accessory: String, route: Any?): Any? {
        val ws = pickMotorSocket(route) ?: return null
        val local = localDaemon.currentSocket()
        if (sendAccessoryOn(ws, ws === local, accessory)) return ws
        // Free to choose (no change of ours pins a connection) and the local socket refused it
        // (e.g. it is closing): the server, if it can reach the daemon.
        if (route != null || ws !== local) return null
        val server = serverWs?.takeIf { canSendMotorViaServer() } ?: return null
        return server.takeIf { sendAccessoryOn(it, false, accessory) }
    }

    /**
     * Tells the motor which attachment the lifter should be using now. While resistance is engaged
     * (or the Kiosk is locked) the change waits: the daemon only runs the bar-tilt cutout while the
     * accessory is BAR, so switching attachments under load could turn that protection off mid-set.
     */
    private fun applyMotorAccessory(accessory: String) {
        motorAccessoryGate.apply(accessory)
    }

    /** Sends the attachment change [applyMotorAccessory] held back, once resistance is off. */
    private fun flushPendingMotorAccessory() {
        motorAccessoryGate.flush()
    }

    /**
     * Server-link twin of [LocalDaemonFailSafeClient.onTelemetryAccessory]: on the first server
     * frame after the server reported its daemon connected, if the daemon shows its HANDLES boot
     * default, the gate sends the newest intent again once resistance is off (see
     * [MotorAccessoryGate.restoreAfterReconnect]). Every frame also lets the gate settle its last
     * send or follow another client's change ([MotorAccessoryGate.noteReported]). Re-sending rather than re-resolving keeps an
     * attachment picked by hand. Before this Kiosk has told the motor anything,
     * [syncMotorAccessoryAfterHydration] does the first send.
     */
    private fun noteServerDaemonAccessory(frame: TelemetryFrame) {
        val first = checkServerDaemonAccessory
        if (first) {
            checkServerDaemonAccessory = false
            motorAccessoryGate.restoreAfterReconnect(frame.accessory, serverLastSeenAccessory)
        }
        motorAccessoryGate.noteReported(frame.accessory, if (first) null else serverLastSeenAccessory)
        serverLastSeenAccessory = frame.accessory
    }

    /**
     * Once the lifters' defaults are loaded, the first time: send the resolved attachment, since the
     * daemon may already have been told one from the cached (default-less) state. Later calls (an
     * unlock, a settings change, a sync) send nothing, so they never override a hand-picked
     * attachment (a hand pick also counts as the first send); a daemon restart is handled by
     * [MotorAccessoryGate.restoreAfterReconnect]. Until an attachment first resolves (e.g. the
     * exercise list is still empty), it is retried after each data sync. Not called from inside
     * [refreshAppState], which also runs before the passcode check.
     */
    private fun syncMotorAccessoryAfterHydration() {
        if (_uiStateFlow.value.authRequired) return
        // Until an attachment resolves (e.g. the exercise list is still empty), stay retryable.
        // Read before the flag: a hand pick that lands while this runs bumps it, and wins.
        val gateGeneration = motorAccessoryGate.generation
        val accessory = _uiStateFlow.value.activeAccessory ?: return
        if (motorAccessoryHydrated.compareAndSet(false, true)) {
            motorAccessoryGate.applyIfUnchangedSince(accessory, gateGeneration)
        }
    }

    fun resetReps() {
        if (_uiStateFlow.value.authRequired) return
        resetSetReps()
        resetBoardReps()
    }

    /** Send `reset_reps` to the board (local daemon first, else via the server). Needs the unlocked kiosk. */
    private fun resetBoardReps() {
        if (_uiStateFlow.value.authRequired) return
        val sentLocal = if (localDaemon.connected.value) localDaemon.resetRepsDirect() else false
        if (!sentLocal && canSendMotorViaServer()) {
            sendWs(buildJsonObject { put("type", "reset_reps") })
        }
    }

    fun syncMockArmsToActiveExercise() {
        val ui = _uiStateFlow.value
        if (ui.authRequired || !ui.isMockMode) return
        val ex = ui.activeExercise?.let { it.copy(accessory = ui.accessoryFor(it, ui.currentStep)) } ?: return
        scope.launch {
            val ok = localDaemon.setMockArmPositionsDirect(ex)
            if (!ok && prefs.syncMode == SyncMode.SERVER_SYNC && prefs.syncServerUrl.isNotBlank()) {
                runCatching { api.syncMockArmPositions(ex) }
            }
        }
    }

    // --- User, Partner, Theme, Unit, Preferences ---

    fun switchUser(userId: String) {
        if (_uiStateFlow.value.authRequired) return
        // Quick switches A -> B -> C compare C's attachment with A's, the first of the chain: a
        // switch overtaken by a newer one applies nothing. Registering (sequence, chain start, gate
        // generation) and committing below share switchAccessoryLock, so an older switch either
        // commits before this one reads the generation or sees it was overtaken and does nothing;
        // it can never invalidate this one's generation. A tap after this point still wins over this
        // switch's result (automatic changes don't count: the commit resolves from current state).
        val (seq, gateGeneration) = synchronized(switchAccessoryLock) {
            val s = switchUserSeq.incrementAndGet()
            if (switchStartAccessory == null) {
                switchStartAccessory = _uiStateFlow.value.activeAccessory ?: ""
                switchStartStep = currentStepKey()
            }
            s to motorAccessoryGate.generation
        }
        scope.launch {
            // One switch at a time, and one overtaken by a newer call does nothing at all (no engine
            // selection, no publish, no attachment), so the engine's active user, the UI's, and the
            // motor's attachment all end up matching the latest switch, whatever order the coroutines run in.
            val current = switchUserMutex.withLock {
                if (switchUserSeq.get() != seq) return@withLock false
                val nextState = localEngine.setActiveUser(userId)
                _uiStateFlow.update { it.copy(sessionState = nextState) }
                // The held count belongs to the previous user: drop it now, not on the next telemetry frame.
                syncSetRepKey()
                if (canSendMotorViaServer()) {
                    sendWs(
                        buildJsonObject {
                            put("type", "set_active_user")
                            put("userId", userId)
                        }
                    )
                }
                // The new lifter's default can change the current exercise's attachment. Load it and
                // apply it before the slower user-scoped refresh (music can take seconds).
                loadPreferredAccessories(listOf(userId))
                synchronized(switchAccessoryLock) {
                    if (switchUserSeq.get() == seq) {
                        // The latest switch always ends the chain, even if it can't apply anything.
                        val accessoryBefore = switchStartAccessory.also { switchStartAccessory = null }
                        val stepChanged = switchStartStep != currentStepKey()
                        switchStartStep = null
                        val change = MotorAccessoryGate.switchCommitChange(
                            before = accessoryBefore,
                            after = _uiStateFlow.value.activeAccessory,
                            stepChanged = stepChanged,
                            target = motorAccessoryGate.target
                        )
                        if (_uiStateFlow.value.activeUser?.id == userId && change != null) {
                            motorAccessoryGate.applyIfUnchangedSince(change, gateGeneration)
                        }
                    }
                }
                true
            }
            // Overtaken while it ran: the newer switch does the refresh and the weight suggestion.
            if (!current || switchUserSeq.get() != seq) return@launch
            refreshUserScopedData(userId)
            if (!isWeightCurrentlyEngaged()) {
                val exId = _uiStateFlow.value.activeExercise?.id
                val pr = _uiStateFlow.value.prs.firstOrNull { it.exerciseId == exId }
                if (pr != null && pr.maxWeightLb > 0) {
                    val suggested = (round((pr.maxWeightLb * 0.85) / 5.0) * 5.0)
                        .coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
                    setWeight(suggested, allowWhileEngaged = false)
                }
            }
        }
    }

    /** Identifies the routine step (or free lift) now: a routine ending or starting changes it too. */
    private fun currentStepKey(): String {
        val ui = _uiStateFlow.value
        // The routine run, not the session id: in server sync that flips between the server's and
        // the local engine's value during a switch, which would look like a step change.
        val routine = if (ui.routineSteps.isEmpty()) {
            "free"
        } else {
            "${ui.activeTemplateName}/${System.identityHashCode(ui.routineSteps)}/${ui.routineSteps.size}"
        }
        return "$routine:${ui.activeExerciseId}:${ui.currentStepIdx}"
    }

    fun togglePartnerMode() {
        val ui = _uiStateFlow.value
        if (ui.authRequired || ui.users.size < 2) return
        val nextEnabled = !ui.sessionState.partnerModeEnabled
        val ids = listOf(ui.users[0].id, ui.users[1].id)
        val nextState = localEngine.setPartnerMode(nextEnabled, ids)
        _uiStateFlow.update { it.copy(sessionState = nextState) }
        if (canSendMotorViaServer()) {
            sendWs(
                buildJsonObject {
                    put("type", "set_partner_mode")
                    put("enabled", nextEnabled)
                    putJsonArray("partnerUserIds") {
                        ids.forEach { add(JsonPrimitive(it)) }
                    }
                }
            )
        }
    }

    fun toggleUnit() {
        if (_uiStateFlow.value.authRequired) return
        val user = _uiStateFlow.value.activeUser ?: return
        val nextUnit = if (Units.isKg(user.weightUnit)) "LB" else "KG"
        scope.launch {
            localEngine.updateUser(user.id, weightUnit = nextUnit)?.let { updated ->
                updateUserInState(updated)
                emitLocalBroadcast("user_updated") {
                    put("user", SwonalJson.encodeToJsonElement(User.serializer(), updated))
                }
                notifyDirtySync()
            }
        }
    }

    fun toggleTheme() {
        if (_uiStateFlow.value.authRequired) return
        val user = _uiStateFlow.value.activeUser ?: return
        val nextTheme = if (user.themeMode == "light") "dark" else "light"
        scope.launch {
            localEngine.updateUser(user.id, themeMode = nextTheme)?.let { updated ->
                updateUserInState(updated)
                emitLocalBroadcast("user_updated") {
                    put("user", SwonalJson.encodeToJsonElement(User.serializer(), updated))
                }
                notifyDirtySync()
            }
        }
    }

    fun updateUserAccent(accentHex: String) {
        if (_uiStateFlow.value.authRequired) return
        val user = _uiStateFlow.value.activeUser ?: return
        scope.launch {
            localEngine.updateUser(user.id, accentColor = accentHex, avatarColor = accentHex)?.let { updated ->
                updateUserInState(updated)
                emitLocalBroadcast("user_updated") {
                    put("user", SwonalJson.encodeToJsonElement(User.serializer(), updated))
                }
                notifyDirtySync()
            }
        }
    }

    fun createHouseholdUser(name: String, accentHex: String) {
        if (_uiStateFlow.value.authRequired) return
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            runCatching { localEngine.createUser(trimmed, avatarColor = accentHex, accentColor = accentHex) }
                .onSuccess { created ->
                    refreshAppState()
                    switchUser(created.id)
                    emitLocalBroadcast("users_updated")
                    notifyDirtySync()
                }
                .onFailure { err ->
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Failed to create profile"))
                }
        }
    }

    /**
     * Saves [forUserId]'s default attachment (null = each exercise's own); [forUserId] is the profile
     * the settings row shows, and the edit is refused unless it is still the active lifter. When the
     * save changes the current exercise's attachment, the motor follows (after the set, if weight is
     * engaged). [onSaved] always runs, with false when nothing was saved (refused, overtaken by a
     * newer edit, or the save failed).
     */
    fun setPreferredAccessory(forUserId: String?, accessory: String?, onSaved: ((Boolean) -> Unit)? = null) {
        val ui0 = _uiStateFlow.value
        val uid = forUserId
        if (ui0.authRequired || uid == null || ui0.activeUser?.id != uid) {
            onSaved?.invoke(false)
            return
        }
        val clean = Accessories.normalize(accessory)
        // Taken here, in tap order: the coroutines below can reach the lock in either order.
        val seq = preferredAccessorySeq.incrementAndGet()
        scope.launch {
            // Save first, then show it: a failed save leaves nothing to undo, and the lock keeps a
            // refresh that read the old value from landing on top of the new one. The before/after
            // comparison and the motor update sit inside the lock too, so quick taps on the cycle
            // button each compare against the previous tap's result, never a stale one.
            preferredAccessoryLock.withLock {
                // A newer edit already saved, or the row's profile is no longer the active one.
                if (seq < preferredAccessorySavedSeq || _uiStateFlow.value.activeUser?.id != uid) {
                    onSaved?.invoke(false)
                    return@withLock
                }
                preferredAccessorySavedSeq = seq
                val accessoryBefore = _uiStateFlow.value.activeAccessory
                // A tap on an attachment while the save runs wins over this default's motor change.
                val gateGeneration = motorAccessoryGate.generation
                val saved = runCatching { localEngine.setPreferredAccessory(uid, clean) }
                    .onSuccess {
                        _uiStateFlow.update { s -> s.copy(preferredAccessories = s.preferredAccessories.withEntry(uid, clean)) }
                    }
                    .onFailure { err ->
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Failed to save default accessory"))
                    }
                    .isSuccess
                onSaved?.invoke(saved)
                val ui = _uiStateFlow.value
                if (saved && ui.activeUser?.id == uid) {
                    // Only when it changes the current exercise's attachment, so a default that does
                    // not apply here never overrides an attachment the lifter picked by hand.
                    val accessoryAfter = ui.activeAccessory
                    if (accessoryAfter != null && accessoryAfter != accessoryBefore) {
                        motorAccessoryGate.applyIfUnchangedSince(accessoryAfter, gateGeneration)
                    }
                }
            }
        }
    }

    fun setShowDemoPip(enabled: Boolean) {
        if (_uiStateFlow.value.authRequired) return
        _uiStateFlow.update { it.copy(showDemoPip = enabled) }
        val uid = _uiStateFlow.value.activeUser?.id ?: return
        scope.launch {
            localEngine.setDemoPip(uid, enabled)
            emitLocalBroadcast("demo_pip_updated") {
                put("userId", uid)
                put("enabled", enabled)
            }
            notifyDirtySync()
        }
    }

    fun cycleTelemetryDisplayMode() {
        val next = _uiStateFlow.value.telemetryDisplayMode.next()
        prefs.telemetryDisplayMode = next
        _uiStateFlow.update { it.copy(telemetryDisplayMode = next) }
    }

    fun toggleSoundMuted() {
        val next = !_uiStateFlow.value.soundMuted
        prefs.soundMuted = next
        _uiStateFlow.update { it.copy(soundMuted = next) }
    }

    fun setDeveloperMode(enabled: Boolean) {
        prefs.developerMode = enabled
        _uiStateFlow.update { it.copy(developerMode = enabled) }
    }

    private fun updateUserInState(updated: User) {
        _uiStateFlow.update { st ->
            st.copy(users = st.users.map { if (it.id == updated.id) updated else it })
        }
    }

    // --- Workouts, Routines, Sets & Rest Timer ---

    fun startWorkoutTemplate(template: WorkoutTemplate) {
        if (_uiStateFlow.value.authRequired) return
        val blocks = template.blocks.ifEmpty {
            runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(template.blocksJson) }
                .getOrDefault(emptyList())
        }
        startWorkoutFromBlocks(
            templateId = template.id.takeIf { it.isNotBlank() },
            templateName = template.name,
            blocks = blocks,
            preferredUserId = template.userId.takeIf { it.isNotBlank() }
        )
    }

    fun updateTemplateSchedule(template: WorkoutTemplate, scheduleDays: List<Int>) {
        if (_uiStateFlow.value.authRequired) return
        val normalized = scheduleDays.filter { it in 0..6 }.distinct().sorted()
        _uiStateFlow.update { st ->
            st.copy(
                templates = st.templates.map { t ->
                    if (t.id == template.id) t.copy(scheduleDays = normalized) else t
                }
            )
        }
        scope.launch {
            runCatching { localEngine.updateTemplate(template.id, scheduleDays = normalized) }
                .onSuccess { updated ->
                    if (updated != null) {
                        _uiStateFlow.update { st ->
                            st.copy(
                                templates = st.templates.map { t ->
                                    if (t.id == updated.id) updated else t
                                }
                            )
                        }
                        emitLocalBroadcast("templates_updated")
                        notifyDirtySync()
                    }
                }
                .onFailure { err ->
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Failed to save schedule"))
                }
        }
    }

    fun startQueuedWorkout() {
        if (_uiStateFlow.value.authRequired) return
        val queued = _uiStateFlow.value.sessionState.queuedWorkout ?: return
        clearQueuedWorkout()
        startWorkoutFromBlocks(
            templateId = queued.templateId.takeIf { it.isNotBlank() },
            templateName = queued.templateName,
            blocks = queued.blocks,
            preferredUserId = queued.userId.takeIf { it.isNotBlank() }
        )
    }

    fun clearQueuedWorkout() {
        localEngine.clearQueuedWorkout()
        sendWs(buildJsonObject { put("type", "clear_queued_workout") })
        _uiStateFlow.update {
            it.copy(sessionState = it.sessionState.copy(queuedWorkout = null))
        }
    }

    private fun startWorkoutFromBlocks(
        templateId: String?,
        templateName: String,
        blocks: List<WorkoutBlock>,
        preferredUserId: String?
    ) {
        val steps = Units.flattenTemplateBlocks(blocks)
        if (steps.isEmpty()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Routine has no exercise steps"))
            return
        }
        val uid = preferredUserId ?: _uiStateFlow.value.activeUser?.id ?: return
        scope.launch {
            if (isWeightCurrentlyEngaged()) {
                disableWeightAndAwait()
            }
            val session = runCatching { localEngine.createSession(uid, templateId) }.getOrNull()
            // The routine may belong to a lifter who isn't active yet; their default must be loaded
            // before the first step resolves its attachment.
            loadPreferredAccessories(listOf(uid))
            val step0 = steps[0]
            val ex0 = _uiStateFlow.value.exercises.firstOrNull { it.id == step0.exerciseId }
            // Publishing the routine and applying its attachment are one unit under
            // switchAccessoryLock, shared with step changes and a finish, so a set-log finish of the
            // previous routine either lands first or sees this one and stands down.
            synchronized(switchAccessoryLock) {
                lastAutoLoggedStepKey = null
                _uiStateFlow.update {
                    it.copy(
                        activeTemplateName = templateName,
                        routineSteps = steps,
                        currentStepIdx = 0,
                        activeExerciseId = step0.exerciseId,
                        sessionPrHits = emptyList(),
                        sessionState = if (session != null) {
                            it.sessionState.copy(activeUserId = uid, activeSessionId = session.id)
                        } else it.sessionState.copy(activeUserId = uid)
                    )
                }
                if (ex0 != null) applyMotorAccessory(_uiStateFlow.value.accessoryFor(ex0, step0, uid))
            }
            setWeight(step0.targetWeightLb, step0.mode, step0.modifierPct, allowWhileEngaged = false)
            resetReps()
            refreshOverload(uid, step0.exerciseId)
            notifyDirtySync()
        }
    }

    fun selectFreeExercise(exercise: Exercise) {
        if (_uiStateFlow.value.authRequired) return
        lastAutoLoggedStepKey = null
        val wasEngaged = isWeightCurrentlyEngaged()
        _uiStateFlow.update {
            it.copy(
                activeTemplateName = null,
                routineSteps = emptyList(),
                currentStepIdx = 0,
                activeExerciseId = exercise.id
            )
        }
        applyMotorAccessory(_uiStateFlow.value.accessoryFor(exercise))
        resetReps()
        val ui = _uiStateFlow.value
        val pr = ui.prs.firstOrNull { it.exerciseId == exercise.id }
        val suggested = if (pr != null && pr.maxWeightLb > 0) {
            (round((pr.maxWeightLb * 0.85) / 5.0) * 5.0)
                .coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
        } else null
        scope.launch {
            if (wasEngaged) {
                disableWeightAndAwait()
                flushPendingMotorAccessory()
            }
            if (suggested != null) {
                setWeight(suggested, allowWhileEngaged = false)
            }
            ui.activeUser?.id?.let { uid ->
                refreshOverload(uid, exercise.id)
            }
        }
    }

    fun stepRoutine(delta: Int) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        if (ui.routineSteps.isNotEmpty()) {
            val wasEngaged = isWeightCurrentlyEngaged()
            // Publishing the step and applying its attachment are one unit under switchAccessoryLock,
            // shared with the set-log advance and a lifter switch's commit, and both read the current
            // state inside it: the attachment always belongs to the step that was published, for the
            // lifter the UI shows (a switch writes its lifter there before it commits).
            val step = synchronized(switchAccessoryLock) {
                val cur = _uiStateFlow.value
                if (cur.routineSteps.isEmpty()) return
                val nextIdx = (cur.currentStepIdx + delta).coerceIn(0, cur.routineSteps.lastIndex)
                if (nextIdx == cur.currentStepIdx) return
                val next = cur.routineSteps[nextIdx]
                _uiStateFlow.update {
                    it.copy(currentStepIdx = nextIdx, activeExerciseId = next.exerciseId)
                }
                val ex = cur.exercises.firstOrNull { it.id == next.exerciseId }
                if (ex != null) applyMotorAccessory(_uiStateFlow.value.accessoryFor(ex, next))
                next
            }
            resetReps()
            scope.launch {
                if (wasEngaged) {
                    disableWeightAndAwait()
                    flushPendingMotorAccessory()
                }
                setWeight(step.targetWeightLb, step.mode, step.modifierPct, allowWhileEngaged = false)
                ui.activeUser?.id?.let { uid ->
                    refreshOverload(uid, step.exerciseId)
                }
            }
        } else if (ui.exercises.isNotEmpty()) {
            val curIdx = ui.exercises.indexOfFirst { it.id == ui.activeExercise?.id }.coerceAtLeast(0)
            val nextIdx = (curIdx + delta + ui.exercises.size) % ui.exercises.size
            selectFreeExercise(ui.exercises[nextIdx])
        }
    }

    fun logCompletedSet(repsOverride: Int? = null) {
        if (_uiStateFlow.value.authRequired) return
        scope.launch { logCompletedSetInternal(repsOverride) }
    }

    /** The set that the open "No reps counted" prompt asks about; cleared when that set ends. */
    @Volatile
    private var repConfirmTarget: SetClaim? = null

    /**
     * "No reps counted" prompt: log the entered count, but only for the set that opened the prompt.
     * If the user, routine step or exercise changed while it was open (e.g. from the companion), the
     * set was logged elsewhere or its workout ended, nothing is logged and the kiosk says so.
     */
    fun confirmRepCount(reps: Int) {
        if (_uiStateFlow.value.authRequired) return
        // Used up by this confirmation: a second tap, or the reset after this log, has nothing to close.
        val target = synchronized(telemetryLock) { repConfirmTarget.also { repConfirmTarget = null } }
        if (target == null) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(PROMPT_SET_CHANGED))
            return
        }
        scope.launch { logCompletedSetInternal(reps, claim = target) }
    }

    /**
     * @param claim for a log queued for a particular set (auto-log, rep prompt): checked here, after
     *   the queueing, so a set that ended meanwhile (logged elsewhere, reset, workout ended or
     *   replaced, user/step/exercise changed) logs nothing and shows [setChangedMessage].
     */
    private suspend fun logCompletedSetInternal(
        repsOverride: Int? = null,
        claim: SetClaim? = null,
        setChangedMessage: String = PROMPT_SET_CHANGED
    ) {
        if (!logSetInFlight.compareAndSet(false, true)) return
        // A tap on an attachment while the set is logged (the reads below suspend) wins over a
        // free-lift partner rotation's attachment (same exercise); a routine's next step still applies.
        val gateGeneration = motorAccessoryGate.generation
        try {
            val ui = _uiStateFlow.value
            val user = ui.activeUser ?: return
            val exercise = ui.activeExercise ?: run {
                // Say why instead of silently doing nothing (never log against a substitute exercise).
                val msg = if (ui.missingExerciseId != null) MISSING_EXERCISE_NOT_LOGGED else NO_EXERCISE_NOT_LOGGED
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
                return
            }
            val telemetry = _telemetryFlow.value
            val step = ui.currentStep
            // The held set count, not telemetry.repCount: the V1 board zeroes that when the weight turns off.
            // Synced to this set first, so a user, step or exercise change since the last frame reads 0.
            val current = syncSetRepKey(ui)
            if (claim != null &&
                (current.claim.generation != claim.generation ||
                    !SetRepTracker.isSameWorkout(claim.sessionId, ui.sessionState.activeSessionId))
            ) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(setChangedMessage))
                return
            }
            val reps = when (val decision = SetRepsPolicy.decide(repsOverride, current.reps, step?.targetReps)) {
                is SetRepsPolicy.Decision.Log -> decision.reps
                is SetRepsPolicy.Decision.Confirm -> {
                    // Nothing counted and no explicit count: never log a guessed rep count; ask instead.
                    // The prompt is modal and covers WEIGHT OFF, and the weight can still be on here
                    // (no rep counted yet, or a set already logged with the weight on), so release it
                    // first and wait for that. If the release fails, keep WEIGHT OFF reachable: no prompt.
                    // A disable request the daemon accepted is not enough: live telemetry must show the weight off.
                    if (!disableWeightAndAwait() || isWeightCurrentlyEngaged()) {
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(RELEASE_FAILED))
                        return
                    }
                    if (!isWeightConfirmedOff()) {
                        // Reads off, but no live telemetry says so. WEIGHT OFF is a toggle and would
                        // try to engage here, so don't point at it.
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(NO_TELEMETRY))
                        return
                    }
                    // Claimed before the release: if the set ends meanwhile, the entered count is not logged.
                    synchronized(telemetryLock) { repConfirmTarget = current.claim }
                    _effectsFlow.tryEmit(KioskEffect.ConfirmReps(decision.suggestedReps))
                    return
                }
            }

            var sessionId = ui.sessionState.activeSessionId
            if (sessionId == null) {
                val created = runCatching { localEngine.createSession(user.id, null) }.getOrNull() ?: return
                sessionId = created.id
                _uiStateFlow.update {
                    it.copy(sessionState = it.sessionState.copy(activeSessionId = sessionId))
                }
            }

            val restSec = step?.restSeconds ?: 60
            val setNumber = step?.setNumber ?: 1

            // Once more right before the write (after any Free Lift session creation): narrows the
            // window in which the set can end elsewhere. Closing it fully needs the server to
            // reject a duplicate set.
            if (claim != null && !isClaimCurrent(claim, sessionId)) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(setChangedMessage))
                return
            }
            val resp = runCatching {
                localEngine.logSet(
                    sessionId = sessionId,
                    userId = user.id,
                    exerciseId = exercise.id,
                    setNumber = setNumber,
                    mode = telemetry.profileMode,
                    modifierPct = telemetry.modifierPct,
                    weightLb = telemetry.targetWeightLb,
                    repsCompleted = reps,
                    restSeconds = restSec
                )
            }.getOrElse { err ->
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Failed to log set"))
                return
            }
            // Logged (counted, entered or auto-logged): the next set starts at 0.
            resetSetReps()

            emitLocalBroadcast("set_logged") {
                put("setLog", SwonalJson.encodeToJsonElement(SetLog.serializer(), resp.setLog))
                put("newPr", resp.newPr)
                put("totalVolume", resp.totalVolume)
            }
            resp.partnerRotation?.let { prRot ->
                emitLocalBroadcast("partner_rotated") {
                    put("userId", prRot.rotatedToUserId)
                    put("targetWeightLb", prRot.targetWeightLb)
                    put("exerciseId", exercise.id)
                }
            }
            notifyDirtySync()

            if (resp.newPr) {
                _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.PERSONAL_RECORD))
                duckMusicForCue(1800)
                val est1Rm = Units.estimateEpley1Rm(telemetry.targetWeightLb, reps)
                val hit = PrHit(exercise.name, est1Rm, telemetry.targetWeightLb, reps)
                _uiStateFlow.update {
                    it.copy(
                        lastPrBanner = exercise.name,
                        sessionPrHits = it.sessionPrHits + hit
                    )
                }
                prBannerJob?.cancel()
                prBannerJob = scope.launch {
                    delay(5000L)
                    _uiStateFlow.update { it.copy(lastPrBanner = null) }
                }
            } else {
                _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.SET_COMPLETE))
                duckMusicForCue(1200)
            }

            val effectiveUid = resp.partnerRotation?.rotatedToUserId ?: user.id
            runCatching { localEngine.getPrs(effectiveUid) }.onSuccess { prs ->
                if (_uiStateFlow.value.activeUser?.id == effectiveUid) {
                    _uiStateFlow.update { it.copy(prs = prs) }
                }
            }
            runCatching { localEngine.listSessions(effectiveUid) }.onSuccess { sessions ->
                if (_uiStateFlow.value.activeUser?.id == effectiveUid) {
                    _uiStateFlow.update { it.copy(recentSessions = sessions) }
                }
            }

            // Advance routine step if active. The advance is from the step this set was logged against
            // (captured above, before the reads that suspend): if the lifter stepped by hand, started
            // another routine or finished meanwhile, that stands and this advance does nothing.
            val updatedUi = _uiStateFlow.value
            if (ui.routineSteps.isNotEmpty()) {
                if (!updatedUi.isSameRoutineStepAs(ui)) return
                val nextIdx = ui.currentStepIdx + 1
                if (nextIdx < ui.routineSteps.size) {
                    val nextStep = ui.routineSteps[nextIdx]
                    val nextEx = updatedUi.exercises.firstOrNull { it.id == nextStep.exerciseId }
                    // Resolve for whoever lifts next (the rotated partner, in Work-In). The partner's
                    // weight was already set by the engine, so only a solo advance sets it here.
                    // A new exercise: apply its attachment even if the lifter tapped one while the set
                    // was being logged (that tap was for the set just finished).
                    // Whoever the engine says lifts now, not effectiveUid: a switch back while the
                    // history loaded makes that stale (an ordinary rotation still resolves for B).
                    // Publishing the step and applying its attachment are one unit under
                    // switchAccessoryLock, shared with stepRoutine and a lifter switch's commit. If the
                    // lifter stepped by hand while the set was logged, that step stands and this
                    // advance does nothing.
                    val advanced = synchronized(switchAccessoryLock) {
                        val cur = _uiStateFlow.value
                        if (!cur.isSameRoutineStepAs(ui)) {
                            false
                        } else {
                            _uiStateFlow.update {
                                it.copy(currentStepIdx = nextIdx, activeExerciseId = nextStep.exerciseId)
                            }
                            if (nextEx != null) {
                                val liftUid = localEngine.getSessionState().activeUserId.ifBlank { effectiveUid }
                                applyMotorAccessory(_uiStateFlow.value.accessoryFor(nextEx, nextStep, liftUid))
                            }
                            true
                        }
                    }
                    if (!advanced) return
                    if (resp.partnerRotation == null) {
                        setWeight(nextStep.targetWeightLb, nextStep.mode, nextStep.modifierPct, allowWhileEngaged = false)
                    }
                    refreshOverload(effectiveUid, nextStep.exerciseId)
                } else {
                    finishWorkoutInternal(expectedStep = ui, expectedSessionId = sessionId)
                }
            } else if (resp.partnerRotation != null && updatedUi.routineSteps.isEmpty()) {
                // Free-lift Work-In: same exercise, next partner. Only their default can change the
                // attachment, so a hand-picked one is kept, and skip it if the lifter has moved on to
                // another exercise meanwhile (selecting it already applied that one's attachment).
                // The engine's own state says who lifts now (the UI's sessionState can lag a frame), so a
                // switch back to the previous lifter meanwhile makes this result stale.
                val ex = updatedUi.activeExercise
                val stillTheirTurn = localEngine.getSessionState().activeUserId == effectiveUid
                if (ex != null && ex.id == exercise.id && stillTheirTurn) {
                    updatedUi.rotationAccessoryChange(ex, user.id, effectiveUid)?.let {
                        motorAccessoryGate.applyIfUnchangedSince(it, gateGeneration)
                    }
                }
            }
        } finally {
            logSetInFlight.set(false)
        }
    }

    fun finishWorkout() {
        scope.launch { finishWorkoutInternal() }
    }

    /**
     * [expectedStep], [expectedSessionId]: the routine step and session a set-log finish was decided
     * from. If the lifter has stepped by hand or left the routine since, or a newer session has
     * started (a routine start creates its session before publishing the routine), the finish is
     * dropped.
     */
    private suspend fun finishWorkoutInternal(expectedStep: KioskUiState? = null, expectedSessionId: String? = null) {
        // Leave the routine first, then complete its session. Checking the expected step, reading
        // the session and leaving the routine are one unit under switchAccessoryLock (shared with
        // stepRoutine, the set-log advance and a lifter switch's commit), so a step or routine start
        // either lands before (and a set-log finish is dropped) or after (and stands): completing
        // the old session below can no longer clear it. The free-lift attachment resolves for the
        // lifter active at that moment.
        val sessionId: String?
        val prHits: List<PrHit>
        synchronized(switchAccessoryLock) {
            val cur = _uiStateFlow.value
            if (expectedStep != null) {
                if (!cur.isSameRoutineStepAs(expectedStep)) return
                if (localEngine.getSessionState().activeSessionId != expectedSessionId) return
            }
            sessionId = expectedSessionId ?: cur.sessionState.activeSessionId
            prHits = cur.sessionPrHits
            val wasInRoutine = cur.routineSteps.isNotEmpty()
            lastAutoLoggedStepKey = null
            // The engine's state too (the UI mirrors it), so nothing puts this session back as active.
            sessionId?.let { localEngine.clearActiveSessionIf(it) }
            _uiStateFlow.update {
                it.copy(
                    activeTemplateName = null,
                    routineSteps = emptyList(),
                    currentStepIdx = 0,
                    sessionPrHits = emptyList(),
                    sessionState = it.sessionState.copy(activeSessionId = null, restTimerEndsAt = null)
                )
            }
            // Back to a free lift: drop the last routine item's pick (e.g. BAR) for the exercise's own.
            // Finishing a free-lift session keeps whatever attachment the lifter chose. The gate holds
            // it until resistance (disabled just below) is confirmed off.
            if (wasInRoutine) {
                _uiStateFlow.value.let { ui -> ui.activeExercise?.let { applyMotorAccessory(ui.accessoryFor(it)) } }
            }
        }
        disableWeight()
        skipRestTimer()
        val completed = if (sessionId != null) {
            runCatching { localEngine.completeSession(sessionId) }.getOrNull()
        } else {
            null
        }
        resetSetReps()
        if (completed != null) {
            _uiStateFlow.value.activeUser?.id?.let { uid ->
                runCatching { localEngine.listSessions(uid) }.onSuccess { sessions ->
                    if (_uiStateFlow.value.activeUser?.id == uid) {
                        _uiStateFlow.update { it.copy(recentSessions = sessions) }
                    }
                }
            }
            _effectsFlow.tryEmit(KioskEffect.ShowWorkoutSummary(completed, prHits))
        }
    }

    fun addRestSeconds(extraSec: Int) {
        if (_uiStateFlow.value.authRequired) return
        val total = (_uiStateFlow.value.restSecondsRemaining + extraSec).coerceAtLeast(1)
        val nextState = localEngine.startRestTimerSeconds(total)
        _uiStateFlow.update { it.copy(sessionState = nextState) }
        sendWs(
            buildJsonObject {
                put("type", "start_rest_timer")
                put("seconds", total)
            }
        )
    }

    fun skipRestTimer() {
        prevRestCountdown = 0
        val nextState = localEngine.setRestTimer(null)
        sendWs(buildJsonObject { put("type", "skip_rest_timer") })
        _uiStateFlow.update {
            it.copy(
                restSecondsRemaining = 0,
                sessionState = nextState
            )
        }
    }

    fun acknowledgeSafetyEvent() {
        _uiStateFlow.update { it.copy(safetyEvent = null) }
    }

    // --- Music Actions ---

    private suspend fun executeSecondaryMusicAction(
        provider: String,
        userId: String,
        action: String,
        volumePct: Int? = null
    ): MusicPlaybackState {
        val local = localLanMusic.controlAction(provider, action, volumePct)
        if (local.isConnected) return local
        if (hasRemoteSync()) {
            return when (action) {
                "play" -> api.playMusic(provider, userId)
                "pause" -> api.pauseMusic(provider, userId)
                "next" -> api.nextTrack(provider, userId)
                "previous" -> api.previousTrack(provider, userId)
                "volume" -> api.setMusicVolume(provider, userId, volumePct ?: 70)
                else -> local
            }
        }
        return local
    }

    fun toggleMusicPlayPause() {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val uid = ui.activeUser?.id ?: return
        val provider = ui.preferredMusicProvider
        val defaultDeviceId = resolvePreferredMusicDeviceId(ui)
        scope.launch {
            runCatching {
                if (provider == "spotify") {
                    if (ui.musicState.isPlaying) {
                        localSpotify.pause(uid)
                    } else {
                        localSpotify.play(uid, deviceId = defaultDeviceId)
                    }
                } else {
                    executeSecondaryMusicAction(provider, uid, if (ui.musicState.isPlaying) "pause" else "play")
                }
            }.onSuccess { st ->
                _uiStateFlow.update { it.copy(musicState = st, musicError = null) }
            }.onFailure { err ->
                _uiStateFlow.update { it.copy(musicError = err.message ?: "Music command failed") }
            }
        }
    }

    fun musicPrevious() {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val uid = ui.activeUser?.id ?: return
        val provider = ui.preferredMusicProvider
        scope.launch {
            runCatching {
                if (provider == "spotify") {
                    localSpotify.previousTrack(uid)
                } else {
                    executeSecondaryMusicAction(provider, uid, "previous")
                }
            }
                .onSuccess { st -> _uiStateFlow.update { it.copy(musicState = st, musicError = null) } }
                .onFailure { err -> _uiStateFlow.update { it.copy(musicError = err.message) } }
        }
    }

    fun musicNext() {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val uid = ui.activeUser?.id ?: return
        val provider = ui.preferredMusicProvider
        scope.launch {
            runCatching {
                if (provider == "spotify") {
                    localSpotify.nextTrack(uid)
                } else {
                    executeSecondaryMusicAction(provider, uid, "next")
                }
            }
                .onSuccess { st -> _uiStateFlow.update { it.copy(musicState = st, musicError = null) } }
                .onFailure { err -> _uiStateFlow.update { it.copy(musicError = err.message) } }
        }
    }

    fun setMusicVolume(volumePct: Int) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val uid = ui.activeUser?.id ?: return
        val provider = ui.preferredMusicProvider
        _uiStateFlow.update { it.copy(musicState = it.musicState.copy(volumePct = volumePct)) }
        scope.launch {
            runCatching {
                if (provider == "spotify") {
                    localSpotify.setVolume(uid, volumePct)
                } else {
                    executeSecondaryMusicAction(provider, uid, "volume", volumePct)
                }
            }
                .onSuccess { st -> _uiStateFlow.update { it.copy(musicState = st, musicError = null) } }
                .onFailure { err -> _uiStateFlow.update { it.copy(musicError = err.message) } }
        }
    }

    fun playMusicUri(uri: String) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val uid = ui.activeUser?.id ?: return
        val provider = ui.preferredMusicProvider
        val defaultDeviceId = resolvePreferredMusicDeviceId(ui)
        scope.launch {
            runCatching {
                if (provider == "spotify") {
                    localSpotify.play(uid, contextUri = uri, deviceId = defaultDeviceId)
                } else if (hasRemoteSync()) {
                    api.playMusic(provider, uid, contextUri = uri, deviceId = defaultDeviceId)
                } else {
                    localLanMusic.controlAction(provider, "play")
                }
            }
                .onSuccess { st -> _uiStateFlow.update { it.copy(musicState = st, musicError = null) } }
                .onFailure { err -> _uiStateFlow.update { it.copy(musicError = err.message) } }
        }
    }

    private fun resolvePreferredMusicDeviceId(ui: KioskUiState): String? {
        val librespot = findLibrespotDevice(ui.musicDevices)
        if (librespot != null && librespot.id != "tonal-gym-librespot") {
            return librespot.id
        }
        val currentActive = ui.musicDevices.firstOrNull { it.isActive }?.id
            ?: ui.musicState.activeDeviceId?.takeIf { it.isNotBlank() }
        if (currentActive != null) return currentActive
        return librespot?.id ?: ui.musicDevices.firstOrNull()?.id
    }

    fun completeSpotifySpeakerAuth(codeOrUrl: String, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        val uid = _uiStateFlow.value.activeUser?.id
        val fallbackUid = uid ?: _uiStateFlow.value.users.firstOrNull()?.id ?: "11111111-1111-4111-8111-111111111111"
        scope.launch {
            runCatching { localSpotify.exchangeKeymasterPkceCode(fallbackUid, codeOrUrl) }
                .onSuccess {
                    notifyDirtySync()
                    if (uid != null) {
                        delay(1500L)
                        refreshMusicAll(uid)
                    }
                    onDone(true, "Tonal Speakers paired with Spotify!")
                }
                .onFailure { err ->
                    onDone(false, err.message ?: "Speaker pairing failed")
                }
        }
    }

    fun transferMusicDevice(deviceId: String) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val uid = ui.activeUser?.id ?: return
        val provider = ui.preferredMusicProvider
        scope.launch {
            runCatching {
                if (provider == "spotify") {
                    localSpotify.transferPlayback(uid, deviceId)
                } else if (hasRemoteSync()) {
                    api.transferMusicDevice(provider, uid, deviceId)
                } else {
                    MusicPlaybackState(isConnected = false)
                }
            }
                .onSuccess { st ->
                    _uiStateFlow.update { it.copy(musicState = st, musicError = null) }
                    refreshMusicAll(uid)
                }
                .onFailure { err -> _uiStateFlow.update { it.copy(musicError = err.message) } }
        }
    }

    fun toggleFavoritePlaylist(playlistId: String) {
        if (_uiStateFlow.value.authRequired) return
        val uid = _uiStateFlow.value.activeUser?.id ?: return
        scope.launch {
            runCatching { localSpotify.toggleFavoritePlaylist(uid, playlistId) }
                .onSuccess { favIds ->
                    _uiStateFlow.update { it.copy(favoritePlaylistIds = favIds.toSet()) }
                    notifyDirtySync()
                }
        }
    }

    fun switchMusicProvider(providerId: String) {
        if (_uiStateFlow.value.authRequired) return
        val user = _uiStateFlow.value.activeUser ?: return
        scope.launch {
            runCatching { localEngine.updateUser(user.id, preferredMusicProvider = providerId) }
                .onSuccess { updated ->
                    if (updated != null) {
                        updateUserInState(updated)
                        notifyDirtySync()
                        refreshMusicAll(updated.id)
                    }
                }
        }
    }

    suspend fun loadPlaylistTracks(playlistId: String): Result<List<MusicTrack>> {
        val ui = _uiStateFlow.value
        val uid = ui.activeUser?.id ?: return Result.failure(IllegalStateException("No active user"))
        return runCatching {
            if (ui.preferredMusicProvider == "spotify") {
                localSpotify.getPlaylistTracks(playlistId, uid)
            } else if (hasRemoteSync()) {
                api.getPlaylistTracks(ui.preferredMusicProvider, playlistId, uid)
            } else {
                emptyList()
            }
        }
    }

    fun clearMusicError() {
        _uiStateFlow.update { it.copy(musicError = null) }
    }

    private fun duckMusicForCue(durationMs: Int) {
        val ui = _uiStateFlow.value
        if (!ui.musicState.isPlaying || !ui.musicState.isConnected) return
        val uid = ui.activeUser?.id ?: return
        scope.launch {
            runCatching {
                if (ui.preferredMusicProvider == "spotify") {
                    localSpotify.duckVolume(uid, targetPct = 25, durationMs = durationMs)
                } else if (hasRemoteSync()) {
                    api.duckMusic(ui.preferredMusicProvider, uid, targetPct = 25, durationMs = durationMs)
                }
            }
        }
    }

    // --- AI Coach & Diagnostics ---

    fun askCoach(prompt: String) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return
        val uid = ui.activeUser?.id ?: return
        val telemetry = _telemetryFlow.value
        val vbt = _vbtFlow.value
        _uiStateFlow.update { it.copy(coachLoading = true) }
        scope.launch {
            runCatching {
                localAiCoach.ask(
                    userId = uid,
                    prompt = trimmed,
                    exerciseName = ui.activeExercise?.name,
                    currentWeightLb = telemetry.targetWeightLb,
                    repCount = telemetry.repCount,
                    meanVelocity = vbt.currentVelocityCmSec,
                    velocityDropPct = vbt.velocityDropPct
                )
            }.onSuccess { resp ->
                _uiStateFlow.update {
                    it.copy(
                        coachLoading = false,
                        coachReply = resp.reply,
                        coachAction = sanitizeCoachAction(resp.suggestedAction)
                    )
                }
            }.onFailure { err ->
                _uiStateFlow.update {
                    it.copy(
                        coachLoading = false,
                        coachReply = "Coach unavailable: ${err.message}",
                        coachAction = null
                    )
                }
            }
        }
    }

    fun executeCoachAction(action: CoachSuggestedAction) {
        if (_uiStateFlow.value.authRequired) return
        val safe = sanitizeCoachAction(action) ?: run {
            _uiStateFlow.update { it.copy(coachAction = null) }
            return
        }
        when (safe.type) {
            "set_weight_delta" -> {
                if (isWeightCurrentlyEngaged()) {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("Disengage weight before applying Coach load change"))
                } else {
                    val delta = safe.deltaLb ?: 5.0
                    setWeight(_telemetryFlow.value.targetWeightLb + delta, allowWhileEngaged = false)
                }
            }
            "skip_rest" -> skipRestTimer()
        }
        _uiStateFlow.update { it.copy(coachAction = null) }
    }

    fun saveCoachConfig(provider: String, model: String, apiKey: String?, baseUrl: String?) {
        if (_uiStateFlow.value.authRequired) return
        scope.launch {
            runCatching { localAiCoach.setConfig(provider = provider, model = model, apiKey = apiKey, baseUrl = baseUrl) }
                .onSuccess { cfg ->
                    _uiStateFlow.update { it.copy(coachConfig = cfg) }
                    notifyDirtySync()
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("AI Coach settings saved"))
                }
                .onFailure { err ->
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Save failed"))
                }
        }
    }

    fun triggerMockBle(action: String) {
        val ui = _uiStateFlow.value
        if (ui.authRequired || !ui.isMockMode) return
        scope.launch {
            val ok = localDaemon.triggerMockBleDirect(action)
            if (!ok) {
                runCatching { api.triggerMockBle(action) }
                    .onFailure { err -> _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "BLE sim failed")) }
            }
        }
    }

    fun triggerMockBarTilt() {
        val ui = _uiStateFlow.value
        if (ui.authRequired || !ui.isMockMode) return
        scope.launch {
            val ok = localDaemon.triggerMockBarTiltDirect(autoEnable = true)
            if (!ok) {
                runCatching { api.triggerMockBarTilt(autoEnable = true) }
                    .onFailure { err -> _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Bar tilt failed")) }
            }
        }
    }

    fun zeroCalibration() {
        if (_uiStateFlow.value.authRequired) return
        scope.launch {
            val direct = localDaemon.zeroCalibrationDirect()
            if (direct != null) {
                _uiStateFlow.update { it.copy(calibrationStatus = direct) }
                _effectsFlow.tryEmit(KioskEffect.ShowMessage("Cable strain gauges zeroed"))
                return@launch
            }
            runCatching { api.zeroCalibration() }
                .onSuccess { cal ->
                    _uiStateFlow.update { it.copy(calibrationStatus = cal) }
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("Cable strain gauges zeroed"))
                }
                .onFailure { err ->
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Calibration failed"))
                }
        }
    }

    fun testHomeAssistant() {
        if (_uiStateFlow.value.authRequired) return
        scope.launch {
            runCatching {
                localHaClient.publishEvent(
                    "test",
                    buildJsonObject {
                        put("source", "kiosk")
                        put("message", "Swonal Home Assistant webhook test")
                    }
                )
                if (hasRemoteSync()) {
                    runCatching { api.testHomeAssistantEvent() }
                }
            }
                .onSuccess {
                    refreshDiagnostics()
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("Home Assistant test event published"))
                }
                .onFailure { err ->
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "HA test failed"))
                }
        }
    }

    /**
     * True (and tells the user) while the boot hook is still handing the motor over. Stock handoff
     * callers check this first so they don't disengage, start the overlay or launch Tonal for nothing.
     */
    fun stockHandoffBlockedByBoot(): Boolean {
        if (com.swonal.kiosk.receiver.BootMotorGate.shared.stockHandoffAllowed()) return false
        _effectsFlow.tryEmit(
            KioskEffect.ShowMessage(com.swonal.kiosk.receiver.BootMotorGate.STOCK_HANDOFF_REFUSED_MESSAGE)
        )
        return true
    }

    suspend fun switchToStockMode(): Boolean {
        if (_uiStateFlow.value.authRequired) return false
        if (stockHandoffBlockedByBoot()) return false
        val ok = localDaemon.switchToStockModeDirect() ||
            runCatching { api.switchToStockMode(); true }.getOrDefault(false)
        if (ok) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Handed motor daemon to Stock Tonal mode"))
        } else {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Failed to switch daemon to Stock mode"))
        }
        return ok
    }

    fun switchToCustomMode() {
        if (_uiStateFlow.value.authRequired) return
        scope.launch {
            val ok = localDaemon.switchToCustomModeDirect()
            if (ok) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage("Switched daemon to Custom mode"))
                return@launch
            }
            runCatching { api.switchToCustomMode() }
                .onSuccess { _effectsFlow.tryEmit(KioskEffect.ShowMessage("Switched daemon to Custom mode")) }
                .onFailure { err -> _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Mode switch failed")) }
        }
    }

    companion object {
        const val MAX_COACH_DELTA_LB = 20.0
        private const val PROMPT_SET_CHANGED = "The set changed while the rep prompt was open. Nothing was logged."
        private const val RELEASE_FAILED = "Could not release the weight. Tap WEIGHT OFF, then log the set again."
        private const val NO_TELEMETRY =
            "Can't confirm the weight is off: no motor telemetry. Check the daemon, then log the set again."
        /** Server telemetry older than this does not confirm the weight state (local socket uses the same 2.5 s). */
        private const val TELEMETRY_LIVE_MS = 2_500L

        /** Covers a slow framework shutdown; cleared early if the power action is aborted or fails. */
        const val POWER_ACTION_ENGAGE_BLOCK_MS = 60_000L

        /**
         * Engage block while the root restart / shut down command runs. Outlasts
         * DevicePower.COMMAND_TIMEOUT_MS (90 s); after that the power action either releases it (quick
         * failure) or holds it until reboot. The daemon maintenance lock is held throughout anyway.
         */
        const val POWER_COMMAND_ENGAGE_BLOCK_MS = 180_000L

        fun findLibrespotDevice(devices: List<MusicDevice>): MusicDevice? {
            return devices.firstOrNull {
                it.name.contains("Tonal Speakers", ignoreCase = true) ||
                    it.name.contains("Tonal Gym", ignoreCase = true) ||
                    it.name.contains("librespot", ignoreCase = true)
            }
        }

        /**
         * Validates & clamps LLM-suggested actions and ignores untrusted LLM label text
         * so a prompt-injected or hallucinated response can never spoof a button label or spike load.
         */
        fun sanitizeCoachAction(raw: CoachSuggestedAction?): CoachSuggestedAction? {
            if (raw == null) return null
            return when (raw.type) {
                "set_weight_delta" -> {
                    val delta = (raw.deltaLb ?: return null).coerceIn(-MAX_COACH_DELTA_LB, MAX_COACH_DELTA_LB)
                    if (delta == 0.0) return null
                    val sign = if (delta > 0) "+" else ""
                    val formatted = String.format(Locale.US, "%s%.1f LB", sign, delta).replace(".0 ", " ")
                    CoachSuggestedAction(type = "set_weight_delta", deltaLb = delta, label = "Adjust $formatted")
                }
                "skip_rest" -> CoachSuggestedAction(type = "skip_rest", deltaLb = null, label = "Skip Rest Timer")
                // Never allow LLM responses to engage/toggle physical motor resistance
                else -> null
            }
        }
    }
}

/** Copy of this map with [key] set to [value], or removed when [value] is null. */
/**
 * Milliseconds on a clock that never steps, for the accessory gate's timing (telemetry freshness,
 * engage settle). Not android.os.SystemClock, which is a throwing stub in JVM unit tests.
 */
private fun monotonicNowMs(): Long = (System.nanoTime() - MONOTONIC_BASE_NS) / 1_000_000L + MONOTONIC_OFFSET_MS

// System.nanoTime's origin is arbitrary (it can be negative): count from class load instead, plus an
// hour, so every reading is positive and a 0 ("never") always compares as long ago.
private val MONOTONIC_BASE_NS = System.nanoTime()
private const val MONOTONIC_OFFSET_MS = 3_600_000L

private fun Map<String, String>.withEntry(key: String, value: String?): Map<String, String> =
    if (value == null) this - key else this + (key to value)
