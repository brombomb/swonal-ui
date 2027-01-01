package com.swonal.kiosk.net

import android.os.SystemClock
import com.swonal.kiosk.db.shelf
import com.swonal.kiosk.db.ShelfEdit
import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.db.ExerciseCatalog
import com.swonal.kiosk.db.BuiltInExerciseCatalog
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.DbThemeLibraryStore
import com.swonal.kiosk.db.countDirtySyncRows
import com.swonal.kiosk.db.themeLibrarySnapshot
import com.swonal.kiosk.db.history.prEventsForSession
import com.swonal.kiosk.engine.LocalAiCoachEngine
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.engine.PartnerNextStep
import com.swonal.kiosk.engine.ActiveWorkoutGuard
import com.swonal.kiosk.engine.holdWorkout
import com.swonal.kiosk.heartrate.DEFAULT_MAX_HR_BPM
import com.swonal.kiosk.heartrate.HEART_RATE_STALE_MS
import com.swonal.kiosk.heartrate.HeartRateCheckpoint
import com.swonal.kiosk.heartrate.HeartRateLiveSnapshot
import com.swonal.kiosk.heartrate.HeartRateRecorder
import com.swonal.kiosk.heartrate.HeartRateZones
import com.swonal.kiosk.integrations.LocalHomeAssistantClient
import com.swonal.kiosk.model.*
import com.swonal.kiosk.ui.history.CelebrationGuard
import com.swonal.kiosk.ui.history.PrCelebration
import com.swonal.kiosk.music.LocalLanMusicProviders
import com.swonal.kiosk.music.LocalSpotifyController
import com.swonal.kiosk.receiver.MotorBootOutcome
import com.swonal.kiosk.social.LocalNostrSwocialEngine
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.theme.ThemeChoices
import com.swonal.kiosk.theme.ThemeLibraryEntry
import com.swonal.kiosk.theme.ThemePack
import com.swonal.kiosk.theme.ThemePackCodec
import com.swonal.kiosk.theme.ThemePackParseResult
import com.swonal.kiosk.theme.ThemePacks
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import com.swonal.kiosk.util.SecretCipher
import com.swonal.kiosk.util.WeightOffConfirmation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round

data class KioskUiState(
    val syncMode: SyncMode = SyncMode.STANDALONE,
    val syncServerUrl: String = "",
    val syncConnected: Boolean = false,
    val syncEpoch: Long = 0,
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
    // The daemon's motor range, per cable; a Tonal 1's 5-100 lb until its /health says (WeightLimits.fromDaemon).
    val weightLimits: WeightLimits = WeightLimits.MACHINE_DEFAULT,
    /** The daemon's `/health` machine_model ("tonal1" / "tonal2"); null until it reports one. */
    val machineModel: String? = null,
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
    /** The lifter [prs] belong to: a lifter switch publishes the new lifter before their records are read. */
    val prsUserId: String? = null,
    val overloadSuggestion: OverloadSuggestion? = null,
    val lastPrBanner: String? = null,
    val safetyEvent: SafetyEvent? = null,
    val restSecondsRemaining: Int = 0,
    val intervalSeconds: Int? = null,
    val intervalPaused: Boolean = false,
    val restPaused: Boolean = false,
    val showDemoPip: Boolean = true,
    /** Each lifter's default attachment (user id -> HANDLES / BAR / ROPE); absent = exercise's own. */
    val preferredAccessories: Map<String, String> = emptyMap(),
    /**
     * The attachment the lifter picked on the kiosk for the exercise shown (exercise id to attachment), the
     * repository's own pick mirrored for the screen, so a pick redraws the off-Tonal dial
     * ([SwonalRepository.shownAttachmentFor]); null with none.
     */
    val shownAttachmentPick: Pair<String, String>? = null,
    /**
     * The attachment each lifter last used per exercise, in Free Lift or a routine
     * ([ExerciseSettingsPolicy.rememberedAccessoryKey]), which [accessoryFor] uses before their default.
     */
    val rememberedAccessories: Map<String, String> = emptyMap(),
    val telemetryDisplayMode: TelemetryDisplayMode = TelemetryDisplayMode.ALWAYS,
    val soundMuted: Boolean = false,
    val developerMode: Boolean = false,
    /** Active lifter's "Auto-Adjust Weights" preference: rep-goal driven ±5/10% between routine sets. */
    val autoAdjustWeights: Boolean = false,
    /**
     * Each lifter's Auto-Adjust setting as the step loads see it (a toggle still being saved, else the last read or
     * save), keyed by user id; absent = not read yet. See [activeAutoAdjustSetting].
     */
    val autoAdjustSettingByUser: Map<String, Boolean> = emptyMap(),
    val experimentalModesEnabled: Boolean = false,
    val daemonExperimentalModesUnsupported: Boolean = false,
    /**
     * True only while the daemon's last `/health` read said it can run a combined mode
     * (`composite_modes: true`); false before any read, after one that failed, from an older daemon,
     * and from when the local daemon disconnects until a read says true again (a read started before
     * the disconnect can still land after it: the flag isn't tied to a socket).
     */
    val compositeModesSupported: Boolean = false,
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
    /** The active session's set logs, for the routine progress card; see [activeSessionSets]. */
    val sessionSets: SessionSets? = null,
    val statusToast: String? = null,
    /** Per-profile "Auto-Complete Set" timer seconds (0 / missing = Off), keyed by user id. */
    val autoCompleteTimerSecByUser: Map<String, Int> = emptyMap(),
    /** The running auto-complete countdown, or null when none is showing. */
    val autoCompleteCountdown: AutoCompleteCountdown? = null,
    /** Per-profile rest-timer preferences, keyed by user id (missing = On, 60 s). */
    val restTimerPrefsByUser: Map<String, RestTimerPrefs> = emptyMap(),
    /**
     * Each lifter's workout-screen layout, keyed by user id; absent = today's layout. Stored with the
     * profile (`users.screen_prefs_json`) and synced; whatever sets it (Settings, the Companion, a
     * sync pull) only changes the screen through MainActivity's WorkoutLayoutGate, with the weight off.
     */
    val workoutLayoutByUser: Map<String, com.swonal.kiosk.model.WorkoutLayout> = emptyMap(),
    /** Per-profile theme pack ids as stored on this kiosk, keyed by user id (missing = Classic). */
    val themePackByUser: Map<String, String> = emptyMap(),
    /** Per-profile Silent Mode (kiosk-only, never synced), keyed by user id (missing = Off). */
    val silentModeByUser: Map<String, Boolean> = emptyMap(),
    /**
     * Moves on every Silent Mode setting change. A state update is accepted when the state still equals the one it
     * started from, so without this a refresh that read the preferences before an Off-then-On pair of taps would find
     * the state back where it began and publish its stale Off. Shown nowhere.
     */
    val silentModeRevision: Long = 0L,
    /** The Free Lift side tag (see [freeLiftSideShown]). */
    val freeLiftSide: FreeLiftSide = FreeLiftSide(),
    /** The rest running is the short "Switch sides" pause after a Side 1 step (see [PerSide]). */
    val restIsSideSwitch: Boolean = false,
    /**
     * The household theme library's live themes, each re-validated by this kiosk's codec (one it
     * can't use has no pack). The home server's copy in server sync mode, this kiosk's own otherwise.
     */
    val themeLibrary: List<ThemeLibraryEntry> = emptyList()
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

    /** The active session's set logs (every lifter's), or null while they haven't been read. */
    val activeSessionSets: List<SetLog>?
        get() = sessionSets?.takeIf { it.sessionId == sessionState.activeSessionId }?.logs

    /** The active lifter's workout-screen layout (today's layout unless they changed it). */
    val workoutLayout: com.swonal.kiosk.model.WorkoutLayout
        get() = activeUser?.id?.let { workoutLayoutByUser[it] } ?: com.swonal.kiosk.model.WorkoutLayout.DEFAULT

    /**
     * The active lifter's own Auto-Adjust setting, null while it hasn't been read yet (or no lifter): unlike
     * [autoAdjustWeights], which keeps the previous lifter's value until the new one's read is published after a
     * switch. The off-Tonal dial reads it.
     */
    val activeAutoAdjustSetting: Boolean?
        get() = activeUser?.id?.let { autoAdjustSettingByUser[it] }

    /** The active lifter's Auto-Complete Set timer in seconds (0 = Off). */
    val autoCompleteTimerSec: Int
        get() = activeUser?.id?.let { autoCompleteTimerSecByUser[it] } ?: 0

    /** The active lifter's rest-timer preferences (On, 60 s when never set). */
    val restTimerPrefs: RestTimerPrefs
        get() = activeUser?.id?.let { restTimerPrefsByUser[it] } ?: RestTimerPrefs()

    /** Whether the Tonal must be silent now: [SilentMode.isActive] for the active lifter and any Work-In partner. */
    val silentModeActive: Boolean
        get() = SilentMode.isActive(activeUser?.id, sessionState, silentModeByUser)

    val activeThemeMode: String
        get() = activeUser?.themeMode ?: "dark"

    val activeAccentHex: String
        get() = activeUser?.accentColor ?: "#00F0FF"

    /**
     * The active lifter's theme pack id: a built-in pack's or a usable library theme's; Classic when
     * unset, unknown, deleted or rejected by this kiosk (the stored id is kept, see [themePackByUser]).
     */
    val activeThemePackId: String
        get() = activeThemePack.id

    /** The active lifter's theme pack (Classic when unset or unusable): its colors, font family and corners. */
    val activeThemePack: ThemePack
        get() = themePackFor(activeUser?.id)

    /**
     * Changes whenever what the active lifter's pack looks like may have changed: its id, and for a
     * library theme its version and content (an update to the selected theme applies in place).
     */
    val activeThemePackKey: String
        get() = activeThemePack.let { "${it.id}@${it.version}#${it.hashCode()}" }

    /** [userId]'s theme pack (see [ThemeChoices.resolve]). */
    fun themePackFor(userId: String?): ThemePack =
        ThemeChoices.resolve(userId?.let { themePackByUser[it] }, themeLibrary)

    /** [userId]'s theme pack id: a built-in pack's or a usable library theme's, Classic otherwise. */
    fun themePackIdFor(userId: String?): String = themePackFor(userId).id

    /** The active lifter's palette: their mode (with [systemNight]), accent and theme pack. */
    fun palette(systemNight: Boolean): SwonalPalette =
        SwonalThemeTokens.resolve(activeThemeMode, activeAccentHex, systemNight, activeThemePack)

    val preferredMusicProvider: String
        get() = activeUser?.preferredMusicProvider?.ifBlank { "spotify" } ?: "spotify"

    /** The active lifter's default attachment, or null to use each exercise's own. */
    val preferredAccessory: String?
        get() = activeUser?.id?.let { preferredAccessories[it] }

    /**
     * The attachment the current exercise uses: routine item pick, then the lifter's remembered one, then their
     * default, then catalog.
     */
    val activeAccessory: String?
        get() = activeExercise?.let { accessoryFor(it, currentStep) }

    /**
     * True while the current exercise is a Smart Bar move ([BarWeight.isBarMove]): its weight is shown and typed
     * as the bar total, and the motor gets half (per arm). Follows the move, not the attachment picked.
     */
    val activeBarMove: Boolean
        get() = BarWeight.isBarMove(activeExercise)

    /**
     * The attachment [exercise] uses as [step] of the routine (or as a free lift when [step] is null)
     * for [userId], who defaults to the active lifter.
     */
    fun accessoryFor(exercise: Exercise, step: RoutineStep? = null, userId: String? = activeUser?.id): String =
        ExerciseSettingsPolicy.resolveAccessory(
            exercise.accessory,
            itemAccessory = step?.accessory,
            remembered = userId?.let { rememberedAccessories[ExerciseSettingsPolicy.rememberedAccessoryKey(it, exercise.id)] },
            userDefault = userId?.let { preferredAccessories[it] }
        )

    val currentStep: RoutineStep?
        get() = routineSteps.getOrNull(currentStepIdx)

    val nextStep: RoutineStep?
        get() = routineSteps.getOrNull(currentStepIdx + 1)

    /**
     * The side the next Free Lift set is for (1 or 2), on a one-side move in Free Lift only; null in a
     * routine (its steps carry their own side) and for other moves. Stored as that set's side.
     */
    val freeLiftSideShown: Int?
        get() {
            if (routineSteps.isNotEmpty()) return null
            val ex = activeExercise ?: return null
            return if (ex.sides != ExerciseFields.SIDES_ONE_SIDE) null
            // Another lifter's tag says nothing about this one's next set: theirs starts at Side 1.
            else PerSide.freeLiftSide(freeLiftSide.takeIf { it.userId == activeUser?.id } ?: FreeLiftSide(), ex.id)
        }

    /**
     * Whether this state is on the same routine run and step as [other]: the same step list (by
     * identity, so restarting the same routine counts as a new run) and the same index.
     */
    fun isSameRoutineStepAs(other: KioskUiState): Boolean =
        routineSteps === other.routineSteps && currentStepIdx == other.currentStepIdx

    /**
     * Who lifts the next set: in Work-In, the partner the engine rotates to after this set
     * (same order as [com.swonal.kiosk.engine.LocalWorkoutEngine.logSet]); otherwise the active lifter.
     * A Side 1 set (a routine step's, or Free Lift's side tag) keeps the turn: the same lifter does Side 2.
     */
    val nextLifterId: String?
        get() {
            val ids = sessionState.partnerUserIds
            if (!sessionState.partnerModeEnabled || ids.size < 2) return activeUser?.id
            if (PerSide.keepsWorkInTurn(currentStep?.side ?: freeLiftSideShown)) return activeUser?.id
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

    /**
     * A cloud or self-hosted AI coach is set up: a provider other than the built-in local one, an
     * API key or a base URL. Only then does the workout screen show the AI coach bar.
     */
    val coachConfigured: Boolean
        get() = coachConfig?.let { it.provider != "local" || it.hasApiKey || !it.baseUrl.isNullOrBlank() } == true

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
/** A step, exercise or workout change couldn't confirm the weight off, so nothing changed. */
const val WEIGHT_ON_NOT_CHANGED = "Turn the weight off first, then try again."
/** A routine set was logged, but the weight couldn't be confirmed off to show the next step. */
const val SET_LOGGED_WEIGHT_ON = "Set logged. Turn the weight off, then tap Next."
/**
 * Side 1 of a per-side set was logged with the weight still on: the step waits (nothing is sent,
 * nothing turned off by itself) for the lifter to turn it off, switch sides and tap Next.
 */
const val SET_LOGGED_SWITCH_SIDES = "Set logged. Turn the weight off, switch sides, then tap Next."
/** Shown when the routine moves on from Side 1 to Side 2 of a set. */
const val SWITCH_SIDES_NOW = "Switch sides: Side 2."
/**
 * "No reps counted" needs the weight off, and no frame can vouch for that (the motor board link is
 * down, only the server's cached frame is shown with the local link down, an engage request no
 * frame has resolved yet, or a stalled stream while a motor is expected): no prompt opens. It
 * doesn't point at WEIGHT OFF: with the weight reading off, that toggle would try to engage it. The
 * wording stays neutral about the cause, since frames may well be streaming (an engage still
 * settling, or fresh link_lost frames): it says the kiosk is waiting for fresh telemetry to show the
 * weight off, to wait a moment and retry (a just-made engage settles within about 1 s), and to check
 * the motor connection if it keeps happening (a link problem persists).
 */
const val WEIGHT_STATE_UNKNOWN_NO_PROMPT =
    "Can't confirm the weight is off yet: waiting for fresh motor telemetry to show it off. Wait a moment and log the set again; if this keeps happening, check the motor connection."
/** A client tried to finish the workout the kiosk shows while the weight may be on (it never turns it off). */
const val REMOTE_FINISH_WEIGHT_ON = "The weight is on. Turn it off on the kiosk, then finish the workout."
/** A client tried to start a workout (or a session for another lifter) while the weight may be on. */
const val REMOTE_START_WEIGHT_ON = "The weight is on. Turn it off on the kiosk, then start the workout."
/**
 * [REMOTE_FINISH_WEIGHT_ON] when no frame reads the weight on, but none can vouch that it is off (an
 * engage request no frame has resolved yet, a motor is expected and no fresh frame came, or fresh
 * `link_lost` frames while a motor is expected). It
 * doesn't point at WEIGHT OFF: with the weight reading off, that toggle would try to engage it. As
 * for [WEIGHT_STATE_UNKNOWN_NO_PROMPT], the wording is neutral about the cause and never claims
 * telemetry is missing: during an engage's settle window fresh "off" frames are still arriving. It
 * says to wait a moment and retry (that settles within about 1 s), and to check the motor connection
 * on the kiosk if it keeps happening (a stalled stream persists).
 */
const val REMOTE_FINISH_WEIGHT_UNKNOWN =
    "Can't confirm the weight is off yet: waiting for fresh motor telemetry to show it off. Wait a moment and finish the workout again; if this keeps happening, check the motor connection on the kiosk."
/** [REMOTE_START_WEIGHT_ON] when the weight state is unknown, as for [REMOTE_FINISH_WEIGHT_UNKNOWN]. */
const val REMOTE_START_WEIGHT_UNKNOWN =
    "Can't confirm the weight is off yet: waiting for fresh motor telemetry to show it off. Wait a moment and start the workout again; if this keeps happening, check the motor connection on the kiosk."
/** Another client logged the routine step shown; the kiosk holds it until the lifter taps Next. */
const val SET_LOGGED_REMOTE = "Set logged from another device. Tap Next when ready."
/** [SET_LOGGED_REMOTE] on a routine's last step: Next does nothing there, the lifter taps Finish. */
const val SET_LOGGED_REMOTE_LAST_STEP = "Set logged from another device. Tap Finish when ready."
/**
 * Another client logged the set shown and nothing waits for Next: Free Lift (the next reps are a new
 * set), or a Work-In rotation moves on to the partner, who has their own set to do on that step.
 */
const val SET_LOGGED_REMOTE_NOT_HELD = "Set logged from another device."
/** A client tried to log the routine step shown again: it is already logged and waiting for Next. */
const val REMOTE_SET_ALREADY_LOGGED = "This set is already logged. Tap Next on the kiosk first."
const val REMOTE_SET_NO_LIFTER = "Choose who lifted this set."
/** A step, exercise or workout change couldn't reach the motor, so nothing changed. */
const val MOTOR_UNREACHABLE_NOT_CHANGED = "Can't reach the motor. Try again."
/**
 * A +/- tap made as another lifter was shown, or as any weight but the kiosk's own weight buttons' (a lifter's, a
 * step's, a coach load, the launch restore, the overload pill, a phone's) went out or was owed
 * ([SwonalRepository.stepWeight]; the exceptions are at its weightLoadSeq): nothing sent.
 */
const val TAP_WEIGHT_CHANGED = "The weight changed as you tapped, so your tap wasn't sent. Tap again."
/**
 * A keypad weight typed for a lifter no longer shown (in their unit, against their load:
 * [SwonalRepository.enterWeight]): nothing sent, and the keypad closes.
 */
const val KEYPAD_LIFTER_CHANGED = "Another lifter is shown now, so that weight wasn't set. Enter it again."
/**
 * A keypad weight typed as a Smart Bar total for a move that is no longer a bar move, or per arm for one that now is
 * ([SwonalRepository.enterWeight]'s typedAsBarTotal): nothing sent, and the keypad closes.
 */
const val KEYPAD_MOVE_CHANGED = "The move changed. Weight not set: enter it again."

/**
 * How long, at most, the lifter's own weight buttons wait for a switched-to lifter's weight to load
 * ([SwonalRepository.switchUser]): the switch normally ends the wait sooner, as its load goes out or it finds none.
 */
const val SWITCH_LOAD_WAIT_MS = 10_000L

/** A weight button pressed while a switched-to lifter's weight is still loading: nothing sent. */
fun switchLoadingMessage(lifterName: String): String =
    if (lifterName.isBlank()) "Loading the lifter's weight. Tap again in a moment."
    else "Loading $lifterName's weight. Tap again in a moment."
/**
 * A coach load tapped while the weight reads on ([SwonalRepository.executeCoachAction]), while the motor software
 * answers (else [MOTOR_UNREACHABLE_NOT_CHANGED]): the suggestion stays.
 */
const val COACH_LOAD_WEIGHT_ON = "Disengage weight before applying Coach load change"
/**
 * A step, exercise or workout change to another attachment is held until a link can tell the motor
 * (no link for longer than the grace, after one was seen), so nothing changed: retrying alone won't help.
 */
const val ATTACHMENT_CHANGE_NEEDS_MOTOR = "Can't reach the motor to change the attachment. Reconnect it, then try again."
/** A routine set was logged, but the next step's attachment or weight couldn't reach the motor. */
const val SET_LOGGED_MOTOR_UNREACHABLE = "Set logged. Can't reach the motor. Check the connection, then tap Next."
/**
 * An AUTO routine step before the kiosk has read what its weight depends on (the lifter's Auto-Adjust setting, or,
 * with it ON, the lifters' saved AUTO weights): it starts at the lowest weight, not a guess, and its own loads once
 * they are read.
 */
const val AUTO_WEIGHT_STILL_READING =
    "Still reading AUTO settings, so this step starts at the lowest weight. " +
        "Its own loads in a moment: don't lift until it does."
/**
 * The AUTO settings were read, but the weight the step waited for didn't load: the weight on, reps counted,
 * the kiosk locked or no motor link.
 */
const val AUTO_WEIGHT_READ_NOT_LOADED =
    "AUTO settings are read, but this step's weight didn't load. " +
        "Turn the weight off and go to the step again, or set it yourself."
/** The kiosk's retries to read the AUTO settings a step waited for all failed: it stays at the lowest weight. */
const val AUTO_WEIGHT_UNREADABLE =
    "Couldn't read AUTO settings, so this step stayed at the lowest weight. " +
        "Set the weight yourself before lifting."
/**
 * A logged step held for a reason that isn't the weight (a Work-In partner's next-step weight that couldn't be
 * worked out). Next turns the weight off first if it is on, then loads that step. It never points at WEIGHT OFF,
 * a toggle, while the weight may read off. Shown as [SET_LOGGED_MOTOR_UNREACHABLE] while the motor software
 * doesn't answer.
 */
const val SET_LOGGED_TAP_NEXT = "Set logged. Tap Next to load the next step's weight."
/**
 * A Work-In routine set was logged, but the partner's weight for the next step couldn't be worked out: the
 * logged step stays, with the partner's weight for it (sent then if it hadn't gone out yet). Next (which turns
 * the weight off first if it is on) then loads that step's own weight for them: its typed weight, or their
 * AUTO weight. Told once; the step is held with [SET_LOGGED_TAP_NEXT], which a later log tap repeats.
 */
fun setLoggedPartnerNextStepUnknown(partnerName: String): String =
    "Set logged. $partnerName's weight for the next step couldn't be worked out. Tap Next to load that step's weight."
/**
 * The lifter pressed WEIGHT OFF while the motor software isn't answering
 * ([SwonalRepository.isMotorSoftwareUnreachable]), or no route took the disengage. Nothing confirms
 * it worked: a daemon that died or stopped streaming leaves the motor board holding its last
 * resistance, so the rear power switch is the way to release it.
 */
const val WEIGHT_OFF_UNANSWERED =
    "The motor software isn't answering, so WEIGHT OFF may not have worked. If the weight is on, use the power switch on the back of the Tonal."
/**
 * The lifter pressed WEIGHT OFF, no route to a motor took it, and none was expected to (no daemon
 * on this Tonal as far as the kiosk knows, e.g. stock Tonal drives the motor): not an outage, but
 * WEIGHT OFF still wasn't confirmed.
 */
const val WEIGHT_OFF_NO_MOTOR_LINK =
    "Swonal isn't connected to the motor, so WEIGHT OFF may not have worked. If the weight is on, use the power switch on the back of the Tonal."
/** A client asked to turn the weight on while the motor software isn't answering: refused, nothing sent. */
const val ENGAGE_REFUSED_MOTOR_UNANSWERED =
    "The motor software isn't answering, so the weight wasn't turned on. If the weight is on, use the power switch on the back of the Tonal."
/** The daemon held a handle / bar button engage: the attachment declared for the step hasn't landed yet. */
const val ACCESSORY_PENDING_MESSAGE = "Attachment still syncing, press the button again."
/**
 * The daemon held a handle / bar button engage: a Companion's next step waits for the set shown to be logged,
 * so a press would start a set at the previous step's load. The kiosk's Weight On still continues the set.
 */
const val STEP_LOAD_PENDING_MESSAGE =
    "The next step's weight loads once this set is logged. Log the set, or tap Weight On to continue this set."
/**
 * The daemon held a handle / bar button engage: a mode switch (Custom / Stock) is handing the motor over, and every
 * engage is held until it finishes. The daemon sends a weight off on such a press (best effort: the message says
 * the engage is blocked, not that the board is off).
 */
const val MODE_SWITCH_IN_PROGRESS_MESSAGE = "Mode switch in progress. Weight On is blocked until it finishes."

/** A "Done off the Tonal" confirmation with no weight entered and none prefilled: nothing is logged. */
const val OFF_TONAL_WEIGHT_NEEDED = "Enter the weight you used to log this set. Nothing was logged."

/**
 * As [STEP_LOAD_PENDING_MESSAGE], once the set is logged: the next step's load is still held back (a lock, a
 * refusal's backoff, a part the motor refused and the kiosk sends again), or sent with no frame showing its
 * weight on the motor yet.
 */
const val STEP_LOAD_SENDING_MESSAGE = "The next step's weight is still on its way to the motor. Press the button again in a moment."
/**
 * The daemon held a handle / bar button engage: a weight the kiosk sent or owes for what it shows (a Work-In partner's,
 * a lifter switch's, a coach load, a load the daemon refused) isn't known to be on the motor yet (owed, it goes out
 * once the weight reads off, or ahead of the kiosk's Weight On), so a press could start the set at the load the motor
 * had before.
 */
const val KIOSK_WEIGHT_PENDING_MESSAGE =
    "The weight shown isn't on the motor yet. Press the button again in a moment."
/**
 * The daemon held a handle / bar button engage: a Companion shows an AUTO step whose weight the kiosk couldn't work
 * out yet, so nothing was loaded and a press would start the set at the previous step's load.
 */
const val AUTO_STEP_WEIGHT_NOT_LOADED_MESSAGE =
    "This step's AUTO weight wasn't loaded. Go to the step again in a moment, or set the weight yourself before lifting."
/**
 * The daemon refused the attachment or weight of what is shown (require_disengaged, ENGAGED): the
 * weight was on when it ran. Owed, and sent once the weight reads off.
 */
const val LOAD_REFUSED_WEIGHT_ON = "The weight was on, so this step isn't loaded yet. Turn the weight off to load it."
/** As [LOAD_REFUSED_WEIGHT_ON], but the daemon's link to the motor board was down (LINK_LOST). */
const val LOAD_REFUSED_MOTOR_LINK = "The motor is reconnecting, so this step isn't loaded yet. It loads once the motor is back."
/** The lifter's own weight pick refused with LINK_LOST (through the server): nothing is owed for it. */
const val LIFTER_WEIGHT_MOTOR_LINK = "The motor is reconnecting, so the weight didn't change."

/** What became of a motor command ([SwonalRepository.setWeight], [SwonalRepository.setAccessory]). */
enum class MotorSend {
    /**
     * A link (the local daemon, or the server's link to its daemon) carried it. One sent with
     * require_disengaged can still be refused when it runs; the daemon replies only then.
     */
    SENT,
    /**
     * Not sent: the kiosk is locked, the weight reads on with `allowWhileEngaged = false`, an
     * experimental mode while those are off, or the caller had nothing to send
     * ([SwonalRepository.applyOverloadSuggestion]: no hint that raises the dial).
     */
    REFUSED,
    /** Not refused, but no link was up to carry it. */
    NO_LINK
}

sealed interface KioskEffect {
    data class PlayCue(val cue: SwonalSoundEngine.Cue) : KioskEffect
    data class ShowWorkoutSummary(val session: WorkoutSession, val prHits: List<PrHit>) : KioskEffect {
        companion object {
            /** The summary is the owner's workout (its totals count only their sets), so it lists only their PRs. */
            fun forOwner(session: WorkoutSession, sessionPrHits: List<PrHit>) =
                ShowWorkoutSummary(session, sessionPrHits.ownedBy(session.userId))
        }
    }
    data class ShowMessage(val message: String) : KioskEffect
    /**
     * "Complete & Log Set" with nothing counted: ask how many reps to log (issue #16). On an exercise done off the
     * Tonal ([offTonal] set) it is always asked, as "Done off the Tonal", with the weight used too.
     */
    data class ConfirmReps(val suggestedReps: Int, val promptId: String, val offTonal: OffTonalEntry? = null) : KioskEffect

    /**
     * The "Done off the Tonal" form of [ConfirmReps]: the weight used, prefilled with [suggestedWeightLb] and shown
     * in [unit]; asked only if [askWeight] (not for a Bodyweight move, which is logged at [suggestedWeightLb]). Null:
     * nothing to prefill (nothing entered or logged for the move, no step weight, no best): the weight box starts
     * blank and Log Set waits for a weight. Never the motor's weight. A Bodyweight move always has one.
     */
    data class OffTonalEntry(val suggestedWeightLb: Double?, val unit: String, val askWeight: Boolean)
    /**
     * Close the "No reps counted" prompt: the set it asks about ended (a phone logged it, the
     * workout ended), or the weight may be coming on while it is open (a frame reads it on, an
     * engage request arrives). The prompt is modal and covers WEIGHT OFF, so it must not stay up
     * over a live load; its count is no longer logged ([SwonalRepository.confirmRepCount] says
     * nothing was logged). [promptId] is the prompt closed ([ConfirmReps.promptId]): a newer prompt's
     * dialog stays open.
     */
    data class DismissRepPrompt(val promptId: String) : KioskEffect
    /** A set was logged as a PR or a "first", or earned awards: play the celebration / note (never modal). */
    data class CelebratePr(val event: PrCelebration.Event) : KioskEffect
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
    private val exerciseCatalogJson: String? = null,
    /** Values older seeds wrote (assets/catalog/legacy-seed.json): lets the reconcile update old rows. */
    private val exerciseLegacySeedJson: String? = null,
    /** App files root for synced form media (`<mediaRootDir>/media`); falls back to DB parent in tests. */
    private val mediaRootDir: java.io.File? = null
) {
    private enum class TelemetrySource { NONE, SERVER, LOCAL }

    private val secretCipher: SecretCipher = secretCipherOverride ?: runCatching { prefs.secretCipher }.getOrElse { PlaintextTestCipher }

    /** Shared by native and HTTP readiness readers, including the HTTPS server. */
    internal val readinessReadMutex = Mutex()

    val localDb: SwonalDatabase = SwonalDatabase(
        dbPath = localDbPath ?: ":memory:",
        cipher = secretCipher,
        loadReadinessProfiles = { com.swonal.kiosk.history.MuscleReadiness.parseProfiles(exerciseCatalogJson) }
    )

    val localAiCoach: LocalAiCoachEngine = LocalAiCoachEngine(localDb, secretCipher, tlsConfig)
    val localHaClient: LocalHomeAssistantClient = LocalHomeAssistantClient(localDb, secretCipher, tlsConfig)
    val localNostr: LocalNostrSwocialEngine = LocalNostrSwocialEngine(localDb, tlsConfig)
    val agentCallConfigStore: com.swonal.kiosk.agent.AgentCallConfigStore =
        com.swonal.kiosk.agent.AgentCallConfigStore(localDb, secretCipher)

    val trainerCamera = com.swonal.kiosk.server.TrainerCameraPreview()

    private val _wsBroadcastFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val wsBroadcastFlow: SharedFlow<String> = _wsBroadcastFlow.asSharedFlow()

    @Volatile
    var syncPokeListener: (() -> Unit)? = null

    @Volatile
    var syncNowHandler: (suspend () -> Result<Unit>)? = null

    @Volatile
    var restoreFromServerHandler: (suspend () -> Result<com.swonal.kiosk.sync.ServerRestoreResult>)? = null

    suspend fun triggerSyncNow(): Result<Unit> {
        val handler = syncNowHandler
            ?: return Result.failure(IllegalStateException("Server sync is only active in Home/Cloud Server Sync mode"))
        return handler()
    }

    suspend fun restoreFromSyncServer(): Result<com.swonal.kiosk.sync.ServerRestoreResult> {
        val handler = restoreFromServerHandler
            ?: return Result.failure(IllegalStateException("Configure Home/Cloud Server Sync URL first"))
        return handler()
    }

    @Volatile
    var sessionCompletedListener: ((WorkoutSession) -> Unit)? = null

    @Volatile
    var sessionEventListener: ((String, JsonObject) -> Unit)? = null

    private val _liveHeartRateFlow = MutableStateFlow<HeartRateLiveSnapshot?>(null)
    val liveHeartRateFlow: StateFlow<HeartRateLiveSnapshot?> = _liveHeartRateFlow.asStateFlow()

    private val heartRateLock = Any()
    private var lastHeartRateElapsedMs: Long = 0L
    private var heartRateSeq: Long = 0L
    private var heartRateExpiryJob: Job? = null

    private val heartRateRecorder = HeartRateRecorder(
        saved = prefs.heartRateDraft?.let { draft ->
            runCatching { SwonalJson.decodeFromString<Map<String, HeartRateCheckpoint>>(draft) }.getOrNull()
        }.orEmpty(),
        persist = { checkpoints ->
            prefs.heartRateDraft = if (checkpoints.isEmpty()) null else SwonalJson.encodeToString(checkpoints)
        }
    )

    fun heartRateZonesForUser(userId: String?): HeartRateZones {
        if (userId.isNullOrBlank()) return HeartRateZones.fromMaxHr(DEFAULT_MAX_HR_BPM)
        return HeartRateZones.parseCsvOrNull(prefs.getHeartRateZonesCsv(userId))
            ?: HeartRateZones.fromMaxHr(prefs.getHeartRateMaxHr(userId))
    }

    private fun monotonicElapsedMs(): Long =
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

    fun freshLiveHeartRate(nowElapsedMs: Long = monotonicElapsedMs()): HeartRateLiveSnapshot? =
        synchronized(heartRateLock) {
            val current = _liveHeartRateFlow.value ?: return@synchronized null
            val activeUserId = localEngine.getSessionState().activeUserId ?: _uiStateFlow.value.activeUser?.id
            if (current.userId != null && activeUserId != null && current.userId != activeUserId) {
                return@synchronized null
            }
            val age = nowElapsedMs - lastHeartRateElapsedMs
            if (age < 0L || age >= HEART_RATE_STALE_MS) return@synchronized null
            current.copy(expiresInMs = (HEART_RATE_STALE_MS - age).coerceAtLeast(1L))
        }

    private fun clearLiveHeartRateIfOwnerMismatch(newActiveUserId: String?) {
        val cleared = synchronized(heartRateLock) {
            val current = _liveHeartRateFlow.value ?: return@synchronized false
            if (current.userId != null && newActiveUserId != null && current.userId != newActiveUserId) {
                heartRateExpiryJob?.cancel()
                heartRateExpiryJob = null
                heartRateSeq++
                lastHeartRateElapsedMs = 0L
                _liveHeartRateFlow.value = null
                true
            } else {
                false
            }
        }
        if (cleared) {
            heartRateRecorder.pause()
            broadcastHeartRateSnapshot(null)
        }
    }

    fun recordHeartRateSample(
        bpm: Int,
        elapsedMs: Long = monotonicElapsedMs(),
        source: String = "ble",
        sensorName: String? = null,
        explicitUserId: String? = null,
        explicitMaxHr: Int? = null
    ): HeartRateLiveSnapshot? {
        if (bpm !in 25..250) return null
        val ui = _uiStateFlow.value
        val session = localEngine.getSessionState()
        val activeUserId = session.activeUserId ?: ui.activeUser?.id
        val explicit = explicitUserId?.takeIf { it.isNotBlank() }
        // Ignore BLE/API samples owned by a different profile than the active lifter so one
        // lifter's wearable never leaks into another lifter's HUD or pauses their active recording.
        if (explicit != null && activeUserId != null && explicit != activeUserId) {
            return null
        }
        val resolvedUserId = explicit ?: activeUserId
        val zones = explicitMaxHr?.takeIf { it in 110..230 }?.let { HeartRateZones.fromMaxHr(it) }
            ?: heartRateZonesForUser(resolvedUserId)
        val zone = zones.zone(bpm)
        val snapshot = HeartRateLiveSnapshot(
            bpm = bpm,
            zone = zone,
            zoneName = HeartRateZones.zoneName(zone),
            source = source,
            sensorName = sensorName?.takeIf { it.isNotBlank() },
            userId = resolvedUserId,
            updatedAt = IsoTime.formatUtc(System.currentTimeMillis()),
            expiresInMs = HEART_RATE_STALE_MS,
            zones = zones
        )
        val seq = synchronized(heartRateLock) {
            val currentActive = localEngine.getSessionState().activeUserId ?: _uiStateFlow.value.activeUser?.id
            if (resolvedUserId != null && currentActive != null && resolvedUserId != currentActive) {
                return null
            }
            val nextSeq = ++heartRateSeq
            lastHeartRateElapsedMs = elapsedMs
            _liveHeartRateFlow.value = snapshot
            heartRateExpiryJob?.cancel()
            heartRateExpiryJob = scope.launch {
                delay(HEART_RATE_STALE_MS)
                clearLiveHeartRate(expectedSeq = nextSeq)
            }
            nextSeq
        }

        val sessionId = session.activeSessionId
        if (!ui.authRequired && !session.partnerModeEnabled && sessionId != null &&
            resolvedUserId != null && session.activeUserId == resolvedUserId
        ) {
            heartRateRecorder.record(sessionId, resolvedUserId, zones, bpm, elapsedMs)
        } else {
            heartRateRecorder.pause()
        }

        // Only broadcast if still the newest sample
        if (synchronized(heartRateLock) { heartRateSeq == seq }) {
            broadcastHeartRateSnapshot(snapshot)
        }
        return snapshot
    }

    fun clearLiveHeartRate(sourceFilter: String? = null, expectedSeq: Long? = null) {
        val cleared = synchronized(heartRateLock) {
            if (expectedSeq != null && heartRateSeq != expectedSeq) return@synchronized false
            val current = _liveHeartRateFlow.value
            if (sourceFilter != null && current != null && current.source != sourceFilter) {
                return@synchronized false
            }
            heartRateExpiryJob?.cancel()
            heartRateExpiryJob = null
            heartRateSeq++
            lastHeartRateElapsedMs = 0L
            if (current != null) {
                _liveHeartRateFlow.value = null
                true
            } else {
                false
            }
        }
        if (expectedSeq == null && sourceFilter == null || cleared) {
            heartRateRecorder.pause()
        }
        if (cleared) {
            broadcastHeartRateSnapshot(null)
        }
    }

    private fun broadcastHeartRateSnapshot(snapshot: HeartRateLiveSnapshot?) {
        val payload = buildJsonObject {
            put("type", "heart_rate")
            if (snapshot != null) {
                put("heartRate", SwonalJson.encodeToJsonElement(HeartRateLiveSnapshot.serializer(), snapshot))
            } else {
                put("heartRate", JsonNull)
            }
        }
        _wsBroadcastFlow.tryEmit(SwonalJson.encodeToString(payload))
        cloudSyncManager.forwardHeartRate(snapshot)
    }

    val localEngine: LocalWorkoutEngine = LocalWorkoutEngine(
        db = localDb,
        heartRateForSession = heartRateRecorder::snapshot,
        // A Work-In partner's weight, inside the set's log: the log follows it up (a free lift sends it
        // again if it is still owed, a routine's advance holds the step), so it isn't owed here. It
        // goes out only while the partner ([lifterId], the lifter the engine rotated to) is still the
        // active lifter, checked under telemetryLock together with the send: another switch can land
        // while the engine looks the weight up, and then nothing goes out. The log's own check that
        // its set is still shown ([stillValid]: exercise or routine step, session, load, and no
        // exercise or step change applied since) is checked in that same step: a pick or a Next can
        // apply during the lookup too, and send its own weight. Once sent, the weight is the
        // partner's only, so a refusal's owed copy never goes out for another lifter. In the set's
        // mode and %, as an owed weight goes out ([deliverableCommand]): in standard if experimental
        // modes were turned off since the set was lifted (the set stays logged in its own mode).
        daemonSetLifterWeight = { lifterId, w, p, m, stillValid ->
            sendLifterWeight(lifterId, workIn = true, stillValid = stillValid) {
                val c = deliverableCommand(weightCommandFor(w, p, m))
                setWeightTracked(
                    c.weightLb, c.mode, c.modifierPct, allowWhileEngaged = false, owedIfLinkLost = false,
                    askedModifierPct = c.askedModifierPct, askedWeightLb = c.askedWeightLb,
                    sizedUnderMaxLb = c.sizedUnderMaxLb
                )
            }
        },
        daemonResetReps = {
            // A set logged through the engine ends the held set even while the kiosk is locked
            // (e.g. the companion logs it); only the board reset itself needs the unlocked kiosk.
            // The kiosk's own log passes its own reset, skipped once a newer set began (logCompletedSetInternal).
            resetSetReps()
            resetBoardReps()
        },
        onSessionEvent = { evType, payload ->
            // A set saved to a session, or its completion, admits it (no lock held here): a started
            // queued workout whose own admission failed leaves the queue now.
            if (evType == "set_logged" || evType == "workout_completed") {
                (payload["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.let { onSessionAdmitted(it.content) }
            }
            handleLocalSessionEvent(evType, payload)
            sessionEventListener?.invoke(evType, payload)
        },
        onSessionCompletedHook = { completed, wasActive ->
            // Completing the active workout through the engine ends its set: drop the held count and
            // close any open rep prompt now. Completing some other session leaves the current set
            // alone. The engine says which it was: the UI state's copy of the session state may
            // already be cleared by now. The kiosk's own finish and a client's complete route
            // (completeSessionUnlessLoaded) leave the session before completing it, so they arrive
            // here as not active and reset in finishWorkoutInternal / completeSessionUnlessLoaded.
            if (wasActive) resetSetReps()
            heartRateRecorder.clearSession(completed.id)
            handleLocalSessionCompleted(completed)
            sessionCompletedListener?.invoke(completed)
            notifyDirtySync()
        },
        // Completing a deleted active workout (e.g. from the companion) isn't a completion, but it
        // still ends the workout's set: drop the held count and close any open rep prompt.
        onActiveSessionDropped = { resetSetReps() }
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

    /**
     * Call after workout sessions are deleted (History delete, a cleanup): retracts their Swocial posts
     * in the background (NIP-09 deletion request, see [LocalNostrSwocialEngine.retractWorkoutPosts]).
     * Returns at once and never throws: relays being offline never blocks or fails the delete. Relays
     * that did not accept the request get it again on later feed syncs (with backoff, capped).
     */
    fun onWorkoutSessionsDeleted(userId: String, sessionIds: Collection<String>) {
        if (sessionIds.isEmpty()) return
        val ids = sessionIds.toList()
        scope.launch { localNostr.retractWorkoutPostsBestEffort(userId, ids) }
    }

    private fun handleLocalSessionCompleted(completed: WorkoutSession) {
        // The PRs of the sets its completion saved, read once: the kiosk's summary of it lists the same ones.
        val prRead = scope.async { workoutPrHits(completed) }
        // Kept only for a workout whose summary the kiosk's Finish waits on: a client's completion
        // of another one is never kept, so none can push it out.
        synchronized(completedPrReads) {
            if (completed.id in summaryPendingIds) completedPrReads.add(completed to prRead)
        }
        scope.launch {
            val sessionPrHits = prRead.await()
            completedPrHitsForTest?.invoke(completed.id, sessionPrHits)
            // Partner mode: publish only the completing lifter's own PRs, as with their sets.
            val prLabels = sessionPrHits.ownedBy(completed.userId).map {
                "${it.exerciseName}: ${round(it.oneRepMaxEst).toInt()} lb 1RM"
            }
            workoutPrLabelsForTest?.invoke(completed.id, prLabels)
            runCatching { localNostr.publishWorkout(completed, prLabels) }
            runCatching {
                localHaClient.publishEvent("workout_completed", workoutCompletedHaPayload(completed, sessionPrHits))
            }
            runCatching { localHaClient.getStatus() }.onSuccess { ha ->
                _uiStateFlow.update { it.copy(haStatus = ha) }
            }
        }
    }

    /**
     * The PRs set in the [completed] workout, from the PR log (`pr_events`): those of the sets its
     * completion saved ([WorkoutSession.setLogs]), the kiosk's own or a client's, each with its lifter
     * and the record it beat.
     * A set saved to it after it completed isn't in its totals, so its PR isn't listed either.
     * Empty (and logged) if the read fails: the summary and the publish go ahead without PRs.
     */
    private suspend fun workoutPrHits(completed: WorkoutSession): List<PrHit> {
        val sessionId = completed.id
        beforeWorkoutPrReadForTest?.invoke(sessionId)
        val setIds = completed.setLogs.mapTo(HashSet()) { it.id }
        return runCatching {
            val snapshotNames = completed.setLogs.mapNotNull { s ->
                val name = s.exercise?.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                s.exerciseId to name
            }.toMap()
            val names = _uiStateFlow.value.exercises.associate { it.id to it.name }
            localDb.prEventsForSession(sessionId).filter { !it.isFirst && it.setLogId in setIds }.mapNotNull { ev ->
                val name = snapshotNames[ev.exerciseId] ?: names[ev.exerciseId] ?: localDb.getExerciseById(ev.exerciseId)?.name ?: return@mapNotNull null
                PrHit(name, Units.estimateEpley1Rm(ev.weightLb, ev.reps), ev.weightLb, ev.reps, userId = ev.userId,
                    prevWeightLb = ev.prevWeightLb, prevReps = ev.prevReps)
            }
        }.getOrElse { t ->
            runCatching { android.util.Log.w("SwonalRepo", "Reading workout $sessionId's PRs failed: ${t.message}", t) }
            emptyList()
        }
    }

    /**
     * The PR reads ([handleLocalSessionCompleted]) of the completions of workouts in
     * [summaryPendingIds], by completion snapshot (the same object, not just the same workout), until
     * the summary takes its own. Guarded by itself, with [summaryPendingIds].
     */
    private val completedPrReads = ArrayList<Pair<WorkoutSession, Deferred<List<PrHit>>>>()

    /**
     * Workouts the kiosk's Finish is completing, each with how many of its Finishes still wait to take
     * their completion's PR read (a stale session_state can let a second one start before the first
     * one's summary).
     */
    private val summaryPendingIds = HashMap<String, Int>()

    /** A kiosk Finish of [sessionId] is about to complete it: keep its completion's PR read. */
    private fun awaitSummaryPrRead(sessionId: String) {
        synchronized(completedPrReads) { summaryPendingIds[sessionId] = (summaryPendingIds[sessionId] ?: 0) + 1 }
    }

    /**
     * A kiosk Finish of [sessionId] no longer waits on a PR read; [taken], the completion it took one
     * for, if any, drops out. Another Finish of it still waiting keeps its own read; once none waits,
     * the workout and its other kept reads (a retry's) are forgotten.
     */
    private fun dropSummaryPrReads(sessionId: String, taken: WorkoutSession? = null) {
        synchronized(completedPrReads) {
            if (taken != null) {
                val kept = completedPrReads.iterator()
                while (kept.hasNext()) if (kept.next().first === taken) { kept.remove(); break }
            }
            val waiting = (summaryPendingIds[sessionId] ?: 0) - 1
            if (waiting > 0) {
                summaryPendingIds[sessionId] = waiting
                return
            }
            summaryPendingIds.remove(sessionId)
            val rest = completedPrReads.iterator()
            while (rest.hasNext()) if (rest.next().first.id == sessionId) rest.remove()
        }
    }

    /**
     * [completed]'s PRs for the kiosk's summary: the read its own completion started, the one its
     * publish uses, so neither a History edit nor another completion (even a retry of this workout
     * that saw a later set) can make them disagree. A read of its own, against [completed]'s sets,
     * only if that read wasn't kept (its completion ran without the Finish waiting on it).
     */
    private suspend fun completedWorkoutPrHits(completed: WorkoutSession): List<PrHit> {
        val read = synchronized(completedPrReads) {
            val own = completedPrReads.firstOrNull { it.first === completed }?.second
            dropSummaryPrReads(completed.id, taken = completed)
            own
        } ?: return workoutPrHits(completed)
        return try {
            read.await()
        } catch (e: CancellationException) {
            // The shared read was cancelled (the repository's scope ended), not this caller: read here.
            if (!currentCoroutineContext().isActive) throw e
            workoutPrHits(completed)
        }
    }

    /** Unit tests only: runs just before a finished workout's PRs are read ([workoutPrHits]). */
    @Volatile
    internal var beforeWorkoutPrReadForTest: (suspend (sessionId: String) -> Unit)? = null

    /** Unit tests only: the PRs a completed workout publishes ([handleLocalSessionCompleted]). */
    @Volatile
    internal var completedPrHitsForTest: ((sessionId: String, hits: List<PrHit>) -> Unit)? = null

    /** Unit tests only: the PR labels a completed workout's Nostr post gets ([handleLocalSessionCompleted]). */
    @Volatile
    internal var workoutPrLabelsForTest: ((sessionId: String, labels: List<String>) -> Unit)? = null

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

    /**
     * After a History edit or undo (ui/history/HistoryEditor.kt): the shown lifter's PR badge,
     * recent workouts and overload hint read the changed sets, and the changed rows sync.
     */
    suspend fun refreshAfterHistoryEdit() {
        _setsLoggedFlow.update { it + 1 }
        notifyDirtySync()
        val uid = _uiStateFlow.value.activeUser?.id ?: return
        // Checked inside each update, against the state it replaces, and the records published with
        // their lifter (as refreshUserScopedData does): a lifter shown meanwhile never gets uid's.
        runCatching { localEngine.getPrs(uid) }.onSuccess { prs -> publishPrs(uid, prs) }
        runCatching { localEngine.listSessions(uid) }.onSuccess { sessions ->
            _uiStateFlow.update { if (it.activeUser?.id == uid) it.copy(recentSessions = sessions) else it }
        }
        _uiStateFlow.value.activeExercise?.id?.let { refreshOverload(uid, it) }
    }

    /**
     * Adds a set just saved to [KioskUiState.sessionSets] at once, so the routine moving on never
     * finds the step it left without its set while the database is read again.
     */
    private fun noteSessionSet(setLog: SetLog) {
        // Counted first: a read begun before this save can't then publish over the set it adds
        _sessionSetsNoted.update { it + 1 }
        _uiStateFlow.update { st ->
            val sets = st.sessionSets
            if (sets == null || sets.sessionId != setLog.sessionId || sets.logs.any { it.id == setLog.id }) st
            else st.copy(sessionSets = sets.copy(logs = sets.logs + setLog))
        }
    }

    internal fun canEditProgramForActiveLifter(userId: String): Boolean {
        val state = uiStateFlow.value
        return !state.authRequired && !state.authChecking && state.activeUser?.id == userId && !isWeightCurrentlyEngaged()
    }

    internal suspend fun programShelf(user: String, edit: ShelfEdit? = null, authorized: () -> Boolean = {
        val state = uiStateFlow.value
        !state.authRequired && !state.authChecking
    }) = localEngine.db.shelf(user, edit, authorized) { prefs.legacyShelf(user) }.also {
            if (edit != null) notifyDirtySync()
        }

    // Finish queued taps in order, even if the library closes immediately.
    internal fun saveProgramShelf(user: String, edit: ShelfEdit, previous: kotlinx.coroutines.Job?) =
        scope.launch {
            previous?.join()
            val state = uiStateFlow.value
            if (!state.authRequired && !state.authChecking && state.activeUser?.id == user) {
                try {
                    programShelf(user, edit) {
                        val live = uiStateFlow.value
                        !live.authRequired && !live.authChecking && live.activeUser?.id == user
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    android.util.Log.w("ProgramShelf", "Could not save program preferences")
                }
            }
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

    init {
        // From the first socket on: a load this kiosk sent with require_disengaged can be refused.
        localDaemon.onLoadRefused = { ws, command, code -> handleLoadRefusal(ws, viaLocal = true, command, code) }
    }

    val localSpotify: LocalSpotifyController = LocalSpotifyController(localDb, localDaemon, scope, tlsConfig)
    val localLanMusic: LocalLanMusicProviders = LocalLanMusicProviders(localDb, secretCipher, localHaClient, tlsConfig)

    val cloudSyncManager: com.swonal.kiosk.sync.CloudSyncManager = com.swonal.kiosk.sync.CloudSyncManager(
        db = localDb,
        engine = localEngine,
        prefs = prefs,
        scope = scope,
        tlsConfig = tlsConfig,
        mediaRootDir = mediaRootDir ?: localDbPath?.let { java.io.File(it).parentFile },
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
        catalogUnlocked = { _uiStateFlow.value.let { !it.authRequired && !it.authChecking } },
        onWorkoutQueued = { payload -> deliverSyncedQueuedWorkout(payload) },
        onThemeLibraryChanged = { revision -> onThemeLibraryChanged(revision) }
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

    fun hasActiveSpeakerPairingSession(userId: String, authUrl: String): Boolean =
        localSpotify.hasActiveSpeakerPkceSession(userId, authUrl)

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
     * Emits once a live server frame reading the weight off has been reconciled and its timestamp
     * stamped. [telemetryFlow] publishes the frame before then, so a check made as it arrives (such
     * as [workoutScreenMayChange]) can't count it yet, and a following frame that is the same doesn't
     * emit again: a change held for the weight to go off is checked again here. Not for a frame that
     * came in more than [MotorAccessoryGate.TELEMETRY_FRESH_MS] before (held up behind the locks) or
     * before the last engage request: the stamp alone would pass it as live. Conflated.
     */
    private val _serverFrameReconciledFlow =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val serverFrameReconciledFlow: SharedFlow<Unit> = _serverFrameReconciledFlow.asSharedFlow()

    /**
     * Reps of the current set (COMPLETED REPS). Unlike the raw [TelemetryFrame.repCount] it is kept
     * after the weight turns off, when the V1 board zeroes its counter, until the set is logged.
     */
    private val _setRepCountFlow = MutableStateFlow(0)
    val setRepCountFlow: StateFlow<Int> = _setRepCountFlow.asStateFlow()

    /**
     * The lifter's +1 / −1 correction included in [setRepCountFlow] ([SetRepTracker.adjustment]),
     * 0 when none: COMPLETED REPS says it was adjusted by hand.
     */
    private val _setRepAdjustmentFlow = MutableStateFlow(0)
    val setRepAdjustmentFlow: StateFlow<Int> = _setRepAdjustmentFlow.asStateFlow()

    /**
     * Whether the current set is held for the +1 / −1 buttons with the weight off
     * ([SetRepTracker.isHeld]): reps counted, a correction, or a tap made for it, not yet logged.
     */
    private val _setRepHeldFlow = MutableStateFlow(false)
    val setRepHeldFlow: StateFlow<Boolean> = _setRepHeldFlow.asStateFlow()

    /**
     * Whether a weight-off auto-log is queued or running for the set shown ([releaseLogClaim]): it
     * logs the count taken at the release, so −1 / +1 are refused until it completes or gives up.
     */
    private val _setRepReleaseLogPendingFlow = MutableStateFlow(false)
    val setRepReleaseLogPendingFlow: StateFlow<Boolean> = _setRepReleaseLogPendingFlow.asStateFlow()

    /** The reps in [setRepCountFlow] an assist made lighter ([AssistedRepTracker]): COMPLETED REPS shows them apart. */
    private val _lighterRepsFlow = MutableStateFlow(AssistedRepTracker.Shown.NONE)
    val lighterRepsFlow: StateFlow<AssistedRepTracker.Shown> = _lighterRepsFlow.asStateFlow()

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
            experimentalModesEnabled = prefs.experimentalModesEnabled,
            themePackByUser = prefs.themePackIdsByUser(),
            users = initialCachedUsers,
            // With the cached users, so a Silent Mode lifter shown before the first refresh (or when it fails)
            // is already held silent.
            silentModeByUser = silentModeFor(initialCachedUsers),
            exercises = initialCachedExercises,
            // Not a selection: [KioskUiState.activeExercise] already shows the first exercise while
            // nothing is selected, and the first refresh picks a default from the loaded library.
            activeExerciseId = null
        )
    )
    val uiStateFlow: StateFlow<KioskUiState> = _uiStateFlow.asStateFlow()

    /**
     * Bumped whenever sets may have changed: a set logged here or by another client, and every
     * [refreshAppState] (which follows sync pulls, restores and imports). Views that show past sets
     * (the "Last time" line) look again on each bump.
     */
    private val _setsLoggedFlow = MutableStateFlow(0L)
    val setsLoggedFlow: StateFlow<Long> = _setsLoggedFlow.asStateFlow()

    /** Counts [noteSessionSet]: a read of the session's sets that one overtakes is dropped and made again. */
    private val _sessionSetsNoted = MutableStateFlow(0L)

    private val _effectsFlow = MutableSharedFlow<KioskEffect>(extraBufferCapacity = 32)
    val effectsFlow: SharedFlow<KioskEffect> = _effectsFlow.asSharedFlow()

    private val _motorUnreachableFlow = MutableStateFlow(false)

    /**
     * [isMotorSoftwareUnreachable], checked every [MOTOR_UNREACHABLE_CHECK_MS] once [start] has run
     * (frames stopping emit nothing, so it can't follow the telemetry flow): drives the kiosk's
     * "motor software not responding" banner and the dial's no-status look.
     */
    val motorUnreachableFlow: StateFlow<Boolean> = _motorUnreachableFlow.asStateFlow()

    private val telemetryLock = Any()
    private val vbtTracker = VbtTracker()
    private val setRepTracker = SetRepTracker()
    private val assistedRepTracker = AssistedRepTracker()
    /** Tests: the clock [assistedRepTracker] reads instead of each frame's arrival time. */
    @Volatile internal var assistedRepClockForTest: (() -> Long)? = null
    private var prevWeightEnabled = false
    private var prevRepCount = 0
    private var activeTelemetrySource = TelemetrySource.NONE
    private var lastAutoLoggedStepKey: String? = null
    /**
     * The claim of the weight-off auto-log queued at the last release, until that log completes or
     * gives up (including its wait behind another log, up to [LOG_SET_WAIT_MS]). It logs the count
     * taken at the release, so [adjustSetReps] refuses a tap on that set meanwhile: a correction it
     * would show and the log then drop. Guarded by [telemetryLock].
     */
    private var releaseLogClaim: SetClaim? = null
    /**
     * When ([monotonicNowMs]) the weight-off cue last played, or -1: a set-complete chime or PR
     * fanfare right after it waits for it to end (see [RepCuePolicy.endOfSetCueDelayMs]).
     */
    @Volatile
    private var weightOffCueAtMs = -1L

    /**
     * The weight came on in a frame of a refused handle press the daemon is confirming off
     * ([TelemetryFrame.heldPressConfirming]: the board's own latch on the press): neither that engage nor its weight off
     * plays a cue (the press's own notice says what happened; one the daemon can't confirm off comes as a cutout, with
     * its alarm). Under [telemetryLock].
     */
    private var heldPressLatchQuiet = false
    /** The last end-of-set cue ([playEndOfSetCue]): an award cue follows it ([scheduleAwardCue]). */
    @Volatile
    private var lastEndOfSetCue: EndOfSetCue? = null
    /**
     * An award cue waiting for the set's own cue to end; every newer celebration cancels it. Touched
     * only by [awardCelebrations]' emit and [scheduleAwardCue], always under [AwardCelebrations]' lock.
     */
    private var awardCueJob: Job? = null
    /**
     * Held for a newer card's cancel and emit, and for an award cue's own emit, so a cue whose delay
     * is already over is emitted before the newer card or not at all, never after it. (One already
     * playing plays to its end.)
     */
    private val awardCueLock = Any()
    /**
     * A routine step whose set was logged but that could not advance: the weight didn't read off,
     * or a step, exercise or workout change asked for meanwhile is still waiting for it. While that
     * step is shown with the lifter who logged it active, no log path (the button, the Auto-Complete
     * timer, the release auto-log) logs it again; another lifter's set on it is theirs to log. Any
     * step, exercise or workout change, a later advance and Finish clear it. Guarded by
     * [telemetryLock], like the step changes.
     */
    private var loggedAwaitingAdvance: LoggedStep? = null
    /**
     * The routine step a set was just logged on, and the set count ([SetRepTracker.generation]) its
     * log started: reps counted on that step from the log until it advances or is held
     * ([loggedAwaitingAdvance]) are not for its set, so they get no countdown cues
     * ([repCueTarget]). A new set (step, exercise or lifter change, another reset) ends it.
     * Guarded by [telemetryLock].
     */
    private var repCuesLoggedSet: Pair<Long, LoggedStep>? = null
    /**
     * Number of workout finishes in progress (they can overlap). While above 0, turning the weight
     * off can't release-auto-log leftover reps and the Auto-Complete timer can't start or log.
     */
    private var finishHolds = 0
    /**
     * Number of paused-workout resume transitions currently in flight (from guarded motor setup
     * through DB commit and UI publication or rollback). While above 0, weight engagement is
     * inhibited so resistance cannot engage on the old exercise while resume is committing.
     * Emergency WEIGHT OFF ([disableWeight]) is NEVER blocked by this counter.
     */
    private val resumeInFlightCount = AtomicInteger(0)
    /**
     * Counts the kiosk's own finishes ([finishWorkoutInternal]). A remote finish whose write failed
     * puts its session back only if none went ahead since it took the session, nor another client's
     * finish of that same session ([remoteFinishSeqs]): [completeSessionUnlessLoaded]. Guarded by
     * [telemetryLock].
     */
    private var finishEpoch = 0L
    /**
     * Per session id, the last remote finish of it not refused ([completeSessionUnlessLoaded]): a
     * second one (a phone retrying) stops the first one's put-back; a finish of another session
     * doesn't. The entry also holds what to put back if the write fails: a second finish that found
     * the session already taken carries on the first one's take, so whichever of them is last can
     * still put the workout back. An entry is removed by the finish that holds it once it is done, or
     * by any finish of that session once its completion is saved. Guarded by [telemetryLock].
     */
    private val remoteFinishSeqs = HashMap<String, RemoteFinishOwner>()

    /**
     * A remote finish's hold on its session's put-back ([remoteFinishSeqs]): its [seq], what the engine
     * and the kiosk's copy had when the session was taken, and [finishEpoch] at that moment.
     */
    private class RemoteFinishOwner(
        val seq: Long,
        val engineTook: LocalWorkoutEngine.TakenSession?,
        val uiHad: Boolean,
        val epoch: Long
    )
    private var remoteFinishSeq = 0L
    private val autoCompleteTimer = AutoCompleteSetTimer()
    private var autoCompleteTickSec = 0
    /** What the countdown belonged to when it ran out; checked again before the deferred log. */
    private var autoCompleteFired: AutoCompleteFire? = null
    /**
     * Per-user count of timer-setting changes and of saves still in flight, so a settings
     * refresh never replaces a newer choice with an older stored value. Guarded by itself.
     */
    private val autoCompleteSettingEdits = HashMap<String, Long>()
    private val autoCompletePendingSaves = HashMap<String, Int>()
    /** The most recent choice per user; saves are serialized and always write this, so the last tap wins. */
    private val autoCompleteLatestChoice = HashMap<String, Int>()
    private val autoCompleteSaveMutex = Mutex()

    /**
     * Workout Screen layout saves, as for the Auto-Complete timer above: per-user edit counts and
     * saves in flight (so a refresh never shows an older stored layout over a newer choice), and the
     * latest choice per user as a function of the stored value, which serialized saves always write.
     * Guarded by [screenPrefsEdits].
     */
    private val screenPrefsEdits = HashMap<String, Long>()
    private val screenPrefsPendingSaves = HashMap<String, Int>()
    private val screenPrefsLatestChoice = HashMap<String, (String?) -> String>()
    private val screenPrefsSaveMutex = Mutex()

    /**
     * Rest-timer setting saves, as for the Auto-Complete timer above (edits, saves in flight, latest
     * choice), but per setting: [restTimerLatestChoice] holds only the settings the lifter changed
     * while saves are in flight, and a save writes only those, so changing one never writes the
     * other from what was shown (a default, before the stored value was read). [restTimerFieldEdits]
     * counts edits of each setting, for [refreshRestTimerSettings]. All guarded by [restTimerSettingEdits].
     */
    private val restTimerSettingEdits = HashMap<String, Long>()
    private val restTimerPendingSaves = HashMap<String, Int>()
    private val restTimerLatestChoice = HashMap<String, RestTimerEdit>()
    private val restTimerFieldEdits = HashMap<String, RestTimerEditSeq>()
    private val restTimerSaveMutex = Mutex()

    /** Rest-timer settings a lifter changed: null = not changed (left as stored). */
    private data class RestTimerEdit(val enabled: Boolean? = null, val defaultSec: Int? = null) {
        /** This edit followed by [next]: the later choice wins for a setting both change. */
        fun then(next: RestTimerEdit) = RestTimerEdit(next.enabled ?: enabled, next.defaultSec ?: defaultSec)
        fun applyTo(prefs: RestTimerPrefs) =
            RestTimerPrefs(enabled = enabled ?: prefs.enabled, defaultSec = defaultSec ?: prefs.defaultSec)
    }

    /** How many times each rest-timer setting was changed (see [refreshRestTimerSettings]). */
    private data class RestTimerEditSeq(val enabled: Long = 0L, val defaultSec: Long = 0L) {
        fun after(edit: RestTimerEdit) = RestTimerEditSeq(
            enabled = if (edit.enabled != null) enabled + 1 else enabled,
            defaultSec = if (edit.defaultSec != null) defaultSec + 1 else defaultSec
        )
    }

    // Week Starts On saves run one at a time; each writes the latest choice for its profile, so
    // quick taps can't leave an older choice stored by finishing last.
    private val weekStartSaveMutex = Mutex()
    private val weekStartLatestChoice = HashMap<String, Int>()

    /** Counts saves published by [updateUserInState]; a refresh notes it before it reads. */
    private val userSaveSeq = AtomicLong()
    /** The [userSaveSeq] of each profile's latest published save. Guarded by itself. */
    private val userSavedAtSeq = HashMap<String, Long>()

    /** Week start chosen for [userId] and not yet saved (tests). */
    internal fun pendingWeekStartChoice(userId: String): Int? =
        synchronized(weekStartLatestChoice) { weekStartLatestChoice[userId] }

    /**
     * Holds automatic attachment changes until resistance is off and the Kiosk is unlocked
     * (see [applyMotorAccessory]); an explicit pick ([setAccessory]) replaces anything waiting.
     * Automatic changes go out with require_disengaged and also wait while the daemon reports its
     * motor board link down, and for a refusal's backoff ([automaticLoadAllowed]).
     */
    private val motorAccessoryGate = MotorAccessoryGate(
        canSendNow = { !_uiStateFlow.value.authRequired && weightOffConfirmed(monotonicNowMs()) },
        send = { accessory, route -> sendAccessoryToMotor(accessory, route, requireDisengaged = false) },
        isRouteOpen = ::isMotorRouteOpen,
        clockMs = { monotonicNowMs() },
        sendAutomatic = { accessory, route -> sendAccessoryToMotor(accessory, route, requireDisengaged = true) },
        canSendAutomaticNow = { automaticLoadAllowed(monotonicNowMs()) }
    )

    /**
     * Whether telemetry shows resistance is off right now (see [MotorAccessoryGate.confirmsWeightOff]).
     * Each source publishes its frame before its timestamp, and this reads the timestamps first, so
     * a fresh timestamp read here always comes with a weight state at least that new.
     */
    private fun weightOffConfirmed(nowMs: Long, lastEngageRequestAtMs: Long = lastEngageRequestAtMs()): Boolean {
        val lastFrameAtMs = lastFrameAtMs()
        val engaged = isWeightCurrentlyEngaged()
        return MotorAccessoryGate.confirmsWeightOff(engaged, nowMs, lastFrameAtMs, lastEngageRequestAtMs)
    }

    /**
     * When the latest frame that may speak for the motor now arrived (monotonic), or 0 if none does.
     * Timestamps only (lock-free), read before the weight state, as [weightOffConfirmed] needs.
     *
     * @param previousWhileReconciling while a server frame is between publishing its weight state
     *   and stamping its timestamp, report the timestamp of the frame before it instead of 0. Only
     *   for [loadBlockedNow]'s engage-request check, which needs to know whether an earlier frame
     *   resolved the request (and reads this frame's weight state itself), not that this one is in.
     */
    private fun lastFrameAtMs(previousWhileReconciling: Boolean = false): Long {
        // A server frame between publishing its weight state and reconciling its attachment: the
        // timestamp still belongs to the previous frame, so "off" isn't confirmed for this one yet.
        if (reconcilingServerFrame && !previousWhileReconciling) return 0L
        // The local link has just (re)connected and its first frame isn't reconciled: the daemon
        // may have restarted on HANDLES, and a fresh server frame can still describe it as it was
        // before (the server may not have reported the restart yet), while an engage would go out
        // on this new socket. Nothing is admitted until that first frame has run the restore check.
        if (localDaemon.isConnectionAwaitingFirstFrame()) return 0L
        // A local frame counts only while its connection is still open and that connection's first
        // frame has been reconciled: a frame from a socket that dropped (or one reopened before its
        // first frame, e.g. after a daemon restart on HANDLES) says nothing about the motor now.
        val localAtMs = if (localDaemon.hasReconciledCurrentConnection()) lastLocalTelemetryAtMs else 0L
        // Likewise a server frame counts only while the server socket is open: once it closed, no
        // newer frame can arrive to correct the last one (as for isWeightConfirmedOff).
        val serverAtMs = if (_uiStateFlow.value.wsConnected) lastServerTelemetryAtMs else 0L
        return maxOf(localAtMs, serverAtMs)
    }

    /** The latest engage request telemetry may not show yet: a kiosk Weight On tap or a Smart Handle press. */
    private fun lastEngageRequestAtMs(): Long = maxOf(lastEnableTapMs.get(), lastHandleEngageMs.get())

    /**
     * Whether an exercise, step, workout or attachment change must wait now: the weight reads on,
     * or an engage request (a Weight On tap, a Smart Handle press) is still unresolved
     * ([MotorAccessoryGate.enableUnresolved]: no frame since it, or under
     * [MotorAccessoryGate.ENGAGE_SETTLE_MS] ago). The unresolved part counts only while a motor is
     * expected ([motorLinkExpected]): once the link has been gone longer than its grace nothing can
     * resolve it, and a change goes ahead as it does with no motor at all. Loads still go out
     * flagged require_disengaged either way. Lock-free and never suspends, so it is safe under
     * [telemetryLock].
     */
    internal fun loadBlockedNow(nowMs: Long = monotonicNowMs()): Boolean {
        if (isWeightCurrentlyEngaged()) return true
        if (!motorLinkExpected()) return false
        // The previous frame's timestamp while a server frame reconciles: an owed attachment is
        // resent from inside that window (resendPendingAttachment), and 0 there would read every
        // engage request this run as unresolved, so with only a server link it would never go out.
        return MotorAccessoryGate.enableUnresolved(nowMs, lastFrameAtMs(previousWhileReconciling = true), lastEngageRequestAtMs())
    }

    /**
     * Before a change that must not happen under load ([loadBlockedNow]), or opening the "No reps
     * counted" prompt (it covers WEIGHT OFF): turns the weight off
     * ([disableWeightAndAwait]) and, if an engage request is still unresolved but the weight reads
     * off, waits for a frame newer than that request past [MotorAccessoryGate.ENGAGE_SETTLE_MS]
     * (bounded: a frame interval's grace after the window), rather than fail inside the window.
     * Never trust its outcome: callers check [loadBlockedNow] again where they apply the change.
     */
    private suspend fun disableWeightForChange() {
        disableWeightAndAwait()
        val deadline = lastEngageRequestAtMs() + MotorAccessoryGate.ENGAGE_SETTLE_MS + MotorAccessoryGate.TELEMETRY_FRESH_MS
        while (loadBlockedNow() && !isWeightCurrentlyEngaged() && monotonicNowMs() < deadline) delay(50L)
    }

    /**
     * Whether a load the kiosk sends by itself again (the accessory gate's held or owed automatic
     * change, a weight a refusal left owed) may go out now: unlocked and [weightOffConfirmed], the
     * daemon doesn't report its motor board link down ([motorBoardLinkLost]: it would refuse it),
     * and no refusal's backoff is running ([loadRefusalRetryAtMs]), so a refusal that came before
     * the frame showing why can't turn into a resend loop.
     */
    private fun automaticLoadAllowed(nowMs: Long): Boolean =
        !_uiStateFlow.value.authRequired && nowMs >= loadRefusalRetryAtMs && !motorBoardLinkLost() &&
            weightOffConfirmed(nowMs)

    /**
     * Whether the daemon reports its link to the motor board down (it streams `link_lost` frames
     * while it reconnects; the board may keep its last resistance meanwhile): it refuses every
     * load sent with require_disengaged then (LINK_LOST), so the kiosk doesn't send one, and a step
     * change waits as if no link could carry it. The frame shown, or the local link's latest while
     * that link is up.
     */
    private fun motorBoardLinkLost(): Boolean =
        _telemetryFlow.value.linkLost ||
            (localDaemon.currentSocket() != null && localDaemon.lastLocalTelemetry.value?.linkLost == true)

    /**
     * Whether a weight that reads off can't be taken as off, for the "No reps counted" prompt (it
     * covers WEIGHT OFF): the daemon reports its motor board link down ([motorBoardLinkLost]), or the
     * frame shown is one the server replayed from its cache (not live: it can predate a daemon
     * restart, or be the startup default) while the local link is down. It asks for no fresh frame
     * (that is [motorFramesStale], only while a motor is expected), so with no motor at all the
     * prompt still opens.
     */
    private fun weightOffUnvouched(): Boolean =
        motorBoardLinkLost() || (_telemetryFlow.value.snapshot && !localDaemon.connected.value)

    /**
     * A motor is expected ([motorLinkExpected]) but no frame that may speak for it now came within
     * [MotorAccessoryGate.TELEMETRY_FRESH_MS], including before the first frame this run: the
     * weight state shown (the startup default, or a stalled stream's last frame) is stale. Lock-free.
     */
    private fun motorFramesStale(nowMs: Long): Boolean {
        if (!motorLinkExpected()) return false
        val at = lastFrameAtMs(previousWhileReconciling = true)
        return at == 0L || (nowMs - at) !in 0L..MotorAccessoryGate.TELEMETRY_FRESH_MS
    }

    /** Tests only: whether no fresh frame speaks for the motor now ([motorFramesStale]). */
    internal fun motorFramesStaleForTest(): Boolean = motorFramesStale(monotonicNowMs())

    /**
     * Monotonic time until which loads the kiosk sends by itself again wait after the daemon refused
     * one ([noteLoadRefusal]). With [loadRefusalStreak] and [lastLoadRefusalAtMs] (guarded by
     * [telemetryLock]), refusals in quick succession back off further.
     */
    @Volatile
    private var loadRefusalRetryAtMs = 0L
    private var loadRefusalStreak = 0
    private var lastLoadRefusalAtMs = 0L

    /** When the kiosk last said a load was refused ([LOAD_REFUSED_WEIGHT_ON]); guarded by [telemetryLock]. */
    private var loadRefusedShownAtMs = 0L

    /** Orders [setPreferredAccessory] calls: a save that reaches the lock after a newer one is dropped. */
    private val preferredAccessorySeq = AtomicLong(0L)
    private var preferredAccessorySavedSeq = 0L

    /** Keeps a default-accessory save from being overwritten by a read that started before it. */
    private val preferredAccessoryLock = Mutex()

    /** Set once the motor has been told the attachment resolved from the hydrated state. */
    private val motorAccessoryHydrated = AtomicBoolean(false)

    /**
     * Orders [switchUser] calls, and holds the attachment from before the first of a quick chain.
     * A switch registers and commits under [telemetryLock], the lock every step, exercise and
     * workout change sends its attachment and shows the step under, so a commit's attachment always
     * belongs to the step shown.
     */
    private val switchUserSeq = AtomicLong(0L)
    /**
     * The last [switchUserSeq] whose switch has settled: published its lifter, or ended its chain
     * with nothing to publish (refused, an unknown or unreadable lifter, or a step of it failing:
     * the latest switch settles however its coroutine ends). Below [switchUserSeq] while a switch is
     * still on its way (a tap not shown yet). Guarded by [telemetryLock].
     */
    private var settledSwitchSeq = 0L
    private val switchUserMutex = Mutex()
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
    /** The last live frame the server relayed from its daemon, as the daemon sent it (see [oweRefusedWeight]). */
    @Volatile
    private var lastServerLiveFrame: TelemetryFrame? = null

    /**
     * Per-lifter Auto-Adjust: the lifter's latest toggle if it is still being saved, else the stored value. A read
     * during which a toggle of theirs was saved (however the toggle and the read began) may hold the older value:
     * it neither replaces the saved value in [autoAdjustKnown], which the loads under telemetryLock use, nor is
     * returned. The newer value is.
     */
    private suspend fun autoAdjustFor(userId: String): Boolean {
        autoAdjustDesired[userId]?.let { return it.enabled }
        val hookFailed = runCatchingCancellable { beforeAutoAdjustReadForTest?.invoke() }.isFailure
        // The lifter's last save as the read begins: a save that lands after this was not seen by the read
        val savedAtRead = synchronized(autoAdjustKnown) { autoAdjustSavedVersion[userId] }
        val read = if (hookFailed) {
            Result.failure(IllegalStateException("Auto-Adjust read failed (test)"))
        } else {
            runCatchingCancellable { localEngine.getAutoAdjustWeights(userId) }
        }
        afterAutoAdjustReadForTest?.invoke()
        val stored = read.getOrElse { return false }
        val known = synchronized(autoAdjustKnown) {
            if (autoAdjustSavedVersion[userId] == savedAtRead) autoAdjustKnown[userId] = stored
            autoAdjustKnownFor(userId)
        }
        publishAutoAdjustSetting(userId)
        // Outside autoAdjustKnown's lock: an AUTO step held for this setting loads now
        loadAutoWeightHeldFor(userId)
        return known
    }

    /** Test hook: runs after [autoAdjustFor]'s database read, before it updates [autoAdjustKnown]. */
    @Volatile
    internal var afterAutoAdjustReadForTest: (suspend () -> Unit)? = null

    /** Test hook: runs in [autoAdjustFor] just before its database read (a throw fails the read). */
    @Volatile
    internal var beforeAutoAdjustReadForTest: (suspend () -> Unit)? = null

    /** Tests only: reads [userId]'s Auto-Adjust setting, as a refresh does ([autoAdjustFor]). */
    internal suspend fun readAutoAdjustForTest(userId: String): Boolean = autoAdjustFor(userId)

    /** Tests only: whether an AUTO step is held for [userId] ([autoWeightHolds]). */
    internal fun autoWeightHeldForTest(userId: String): Boolean =
        synchronized(telemetryLock) { autoWeightHolds.any { it.userId == userId } }

    /** Tests only: [userId]'s Auto-Adjust setting as the step loads see it, or null while not read or toggled yet. */
    internal fun autoAdjustKnownForTest(userId: String): Boolean? = autoAdjustKnownOrNull(userId)

    /** Test hook: runs before an Auto-Adjust toggle's save ([setAutoAdjustWeights]) writes the database. */
    @Volatile
    internal var beforeAutoAdjustSaveForTest: (suspend () -> Unit)? = null

    /** An Auto-Adjust toggle not yet saved; [version] is its [autoAdjustToggleVersion], so two taps never compare equal. */
    private data class PendingAutoAdjust(val version: Long, val enabled: Boolean)

    /** Latest Auto-Adjust toggle per lifter, written in order by [autoAdjustWriteMutex]. */
    private val autoAdjustDesired = java.util.concurrent.ConcurrentHashMap<String, PendingAutoAdjust>()
    private val autoAdjustWriteMutex = Mutex()

    /** Bumped on every Auto-Adjust toggle; a refresh that read the setting before a newer toggle is dropped. */
    private val autoAdjustToggleVersion = AtomicLong(0L)

    private val started = AtomicBoolean(false)
    /**
     * One set log at a time. The button and the prompt's confirm wait their turn (up to
     * [LOG_SET_WAIT_MS]); the automatic logs (release, Auto-Complete timer) skip when it is held.
     */
    private val logSetMutex = Mutex()

    /** Whether a set is being logged right now; only read, so the screen isn't rebuilt around it. */
    val isSetLogRunning: Boolean get() = logSetMutex.isLocked
    /** The awards a logged set earned, checked and celebrated after [logSetMutex] is released. */
    internal val awardCelebrations = AwardCelebrations.of(localDb, scope, uiStateFlow) {
        // An older card's award sound still waiting must not follow this card on screen.
        synchronized(awardCueLock) {
            awardCueJob?.cancel()
            _effectsFlow.tryEmit(KioskEffect.CelebratePr(it))
        }
        scheduleAwardCue(it)
    }
    private val experimentalSyncMutex = Mutex()
    private val experimentalSyncPending = AtomicBoolean(prefs.experimentalModesSyncPending)

    private fun setExperimentalSyncPending(pending: Boolean) {
        experimentalSyncPending.set(pending)
        prefs.experimentalModesSyncPending = pending
    }
    /**
     * Bumped (under [telemetryLock]) each time a saved set shows as logged, with
     * [lastCommittedSetKey] the set ([setKeyOf]) it was, so a waiting tap can tell whether its own
     * set was logged meanwhile ([isTapStillOpen]). Free Lift: as soon as it is saved. A routine
     * step: only once the routine has advanced (or finished), or the step is held as logged: a tap
     * made while the logged step still shows is for that set, and must not log the next step.
     */
    private val committedSetSeq = AtomicLong(0L)
    /** Guarded by [telemetryLock]. */
    private var lastCommittedSetKey: String? = null
    /**
     * Bumped by every step, exercise or workout change request ([stepRoutine], [selectFreeExercise],
     * [startWorkoutFromBlocks]; also claimed by compare-and-set by the launch restore
     * ([LaunchRestoreClaim]) and a server Work-In rotation's remembered weight
     * ([loadRotatedPartnerFreeLiftWeight])). One that has to wait for the weight to go off applies only while it
     * is still the latest, so rapid taps never land out of order, and a logged set's advance gives
     * way to one asked for while that set was saving or waiting.
     */
    private val exerciseChangeSeq = AtomicLong(0L)
    /** The last [exerciseChangeSeq] request that changed the screen. Guarded by [telemetryLock]. */
    private var appliedExerciseChangeSeq = 0L
    // A server state may legitimately show another lifter than the local engine. That overlay
    // can select a partner only while both the screen and the underlying engine snapshot still match.
    private var serverLifterOverlay: Pair<SharedSessionState, SharedSessionState>? = null
    // The engine's lifter revision ([LocalWorkoutEngine.sessionStateWithLifterRevision]) the overlay was taken over:
    // any change of the engine's lifter since ends it for a held AUTO step ([lifterLiftingLocked]).
    private var serverLifterOverlayRevision = 0L

    /** The exercise the server's last session_state named (null: none, or not since connecting). Guarded by [telemetryLock]. */
    private var lastServerExerciseId: String? = null
    /**
     * The last session a server session_state named (one naming none leaves it), or null if none
     * has since this server's settings were applied. Not the kiosk's copy of the session state:
     * the session mirror and [refreshAppState] write the local engine's session over that, which
     * in server mode can differ from the server's. Guarded by [telemetryLock].
     */
    private var lastServerSessionId: String? = null
    private data class HeldServerExercise(val exerciseId: String, val changeSeq: Long)
    /**
     * A Free Lift exercise another client picked (a server session_state) while the weight may have
     * been on, shown once it reads off if [exerciseChangeSeq] is still its [HeldServerExercise.changeSeq]
     * ([applyHeldServerExercise]). Guarded by [telemetryLock].
     */
    private var heldServerExercise: HeldServerExercise? = null

    /**
     * The lift number for remembered settings. Bumped under [telemetryLock] when a live frame shows the
     * weight engage ([onEngageLocked], a frame from a switched telemetry source included: that edge
     * starts nothing else), and when a set is logged while the weight is still engaged
     * ([rememberLoggedLocked]), so reps done after a mid-lift log count as a newer lift. 0 until the
     * first engage is seen. A higher number is a newer lift ([NewestReleaseTracker]).
     */
    private val liftSeq = AtomicLong(0L)

    // A Companion-run program can have no native routine step. Its scaled weight must
    // not replace the Free Lift baseline the next percentage is calculated from.
    private data class ReducedProgramSet(val session: String, val user: String, val step: RemoteAutoStep) {
        fun repsFor(userId: String, exerciseId: String): Int? =
            step.targetReps.takeIf { userId == user && exerciseId == step.exerciseId }
    }
    private var reducedProgramSet: ReducedProgramSet? = null
    private var reducedLift: ReducedProgramSet? = null

    /**
     * The board's count rose during the current engagement ([noteLiftRepsLocked]), or the lifter
     * corrected this engagement's count by hand with the weight on ([adjustSetReps]; not a count held
     * from an earlier engagement); cleared on each engage. A release remembers the lift only then, and
     * only with reps of its own
     * ([onReleaseLocked]): after a mid-lift log, only the reps counted since make a newer lift, and
     * nothing counted since still remembers nothing. Guarded by [telemetryLock].
     */
    private var repsCountedThisLift = false

    /**
     * A mid-lift log's reps, while they are still in the held set count ([SetRepTracker.setReps]):
     * recorded only if the logged set is still the one counting when the log is remembered
     * ([rememberLoggedLocked]) with no re-engage since, and only until that set ends or the next
     * engage ([consumedRepsGeneration]). The log usually ends it first (the kiosk's own inside the
     * engine's log), and then nothing is recorded: the count is the next set's. Where it doesn't (a
     * phone log, which ends it right after in the same locked check when it uses the set up, or a
     * log that didn't end it: a phone log whose session changed during the save, or a Work-In kiosk
     * log the engine didn't end because its lifter or session changed), a release before then
     * counts only the reps after them.
     * Guarded by [telemetryLock].
     */
    private var consumedReps = 0
    /** The set's lighter reps that log took (capped at its count: held ones above a dipped count stay the release's). Guarded by [telemetryLock]. */
    private var consumedLighterReps = 0
    private var consumedRepsGeneration = -1L

    /** The lift ([liftSeq]) last logged, kiosk or phone: a later log never remembers it again. Guarded by [telemetryLock]. */
    private var lastLoggedLiftId = 0L

    /** The last lift released with reps counted, as captured at its release ([onReleaseLocked]). Guarded by [telemetryLock]. */
    private var lastReleasedLift: RememberedLift? = null

    /**
     * The count ([SetRepTracker.countId]) [lastReleasedLift] was released with: a kiosk log of that same
     * count records the lift's load ([releasedLiftForLogLocked]). Guarded by [telemetryLock].
     */
    private var lastReleasedLiftCountId = NO_COUNT_ID

    /** Every lifter's remembered settings in memory ([RememberedSettingsCache]). Guarded by [telemetryLock]. */
    private val rememberedCache = RememberedSettingsCache()

    /** Which lift last saved each lifter's memory per exercise and scope; used only by the save queue's coroutine. */
    private val savedLifts = NewestReleaseTracker()

    /** The remembered lifts' saves, in the order they were decided under [telemetryLock] ([rememberLocked]). */
    private val rememberSaves = ReleaseSaveQueue<RememberedLift>(scope) { saveRememberedLift(it) }

    /**
     * Which lifts ([liftSeq]) a reported safety cutout counts for: a cutout lift is remembered but never
     * auto-adjusted. Releases and reports are noted under [telemetryLock].
     */
    private val cutouts = CutoutAttribution(CUTOUT_GRACE_MS)

    /** The latest AUTO lift noted that may adjust ([rememberLocked]), so a cutout reported just after it re-notes it unadjusted. Guarded by [telemetryLock]. */
    private var lastAutoLift: RememberedLift? = null

    /** Auto-Adjust "First Set Only": the first logged AUTO lift per workout, lifter and exercise. Guarded by [telemetryLock]. */
    private val firstSetGate = AutoAdjustFirstSetGate()

    /** "Keep Weight Changes": weights set by hand, for the routine's other sets planned the same. Guarded by [telemetryLock]. */
    private val weightCarry = WeightCarry()

    /** Each lifter's Auto-Adjust setting as last read or saved, for loads under [telemetryLock] that can't wait for the database. */
    private val autoAdjustKnown = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** Per lifter, the [autoAdjustToggleVersion] of their last saved toggle. Guarded by [autoAdjustKnown]'s monitor. */
    private val autoAdjustSavedVersion = HashMap<String, Long>()

    /**
     * The launch restore ran, or the lifter took over before it could ([maybeRestoreSettingsOnLaunch]):
     * set by the restore's claim ([LaunchRestoreClaim]) or by a takeover that claims no
     * [exerciseChangeSeq] ([markLaunchRestoreTakenOver]). Only a claimed attempt that failed for a
     * reason that can pass (no motor link, refused while the weight came on) clears it again, and
     * never after a takeover ([launchRestoreTakenOver]).
     */
    private val launchSettingsRestored = AtomicBoolean(false)

    /**
     * The lifter took over from the launch restore (a lifter switch, a Work-In rotation, an engage
     * after the weight was seen off, a hand change): set once and never cleared, so a restore attempt
     * that releases its claim to retry ([maybeRestoreSettingsOnLaunch]) can't undo a takeover.
     */
    private val launchRestoreTakenOver = AtomicBoolean(false)

    /**
     * The [exerciseChangeSeq] the launch restore compares against: 0 at launch, then the change
     * request of a claimed attempt that failed retryably and released its claim. Any other change
     * since is the lifter's, and ends the restore for good.
     */
    private val launchRestoreBaseSeq = AtomicLong(0L)

    /**
     * [monotonicNowMs] before which the launch restore makes no new attempt: set when an attempt gave
     * its claim back ([LaunchRestoreClaim.release]), so a send that keeps failing (no link, refused)
     * is retried after [launchRestoreRetryMs], not on every weight-off frame. 0 until then.
     */
    @Volatile
    private var launchRestoreRetryAtMs = 0L

    /** [LAUNCH_RESTORE_RETRY_MS]; unit tests shorten it rather than wait out the real one. */
    @Volatile
    internal var launchRestoreRetryMs = LAUNCH_RESTORE_RETRY_MS

    /**
     * The lifter the last [refreshAppState] showed ([noteActiveLifterShown]); null until the first
     * refresh names one, so the first load at startup is not a lifter switch.
     */
    private val lastShownLifterId = AtomicReference<String?>(null)

    /** A launch restore is running (at most one at a time). */
    private val launchRestoreInFlight = AtomicBoolean(false)

    /** Set once bootstrap finished and the kiosk is unlocked, so the launch restore never races the auth check. */
    @Volatile
    private var launchRestoreReady = false

    /** A live motor frame has been published (before that, the default frame's "weight off" means nothing). */
    @Volatile
    private var motorFrameSeen = false

    /**
     * A live frame has shown the weight off. Until then an engage is a lift already in progress when the
     * app started: it is not the lifter taking over, and its release still lets the restore run.
     */
    @Volatile
    private var launchRestoreSawWeightOff = false
    private val lastEnableTapMs = AtomicLong(0L)
    /**
     * When a Smart Handle `toggle_weight` press arrived with the weight reading off (monotonic): the
     * daemon engages on it by itself, before any frame here shows it ([lastEngageRequestAtMs]).
     */
    private val lastHandleEngageMs = AtomicLong(0L)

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

    private val serverSocketLock = Any()
    @Volatile
    private var serverWs: WebSocket? = null
    @Volatile
    private var lastServerFrameAtMs: Long = 0L
    @Volatile
    private var lastServerTelemetryAtMs: Long = 0L
    /**
     * The server frame behind [lastServerTelemetryAtMs], or null: set and cleared with it. For
     * [themeStyleMayChange], which needs everything it asks about that frame to be about the same one.
     */
    @Volatile
    private var lastReconciledServerFrame: ReconciledServerFrame? = null

    /**
     * [arrivedAtMs]: when the frame came in (monotonic, read before the locks). [lastServerTelemetryAtMs] is
     * when it was reconciled, which can be long after a frame held up behind the locks arrived.
     */
    private class ReconciledServerFrame(val frame: TelemetryFrame, val arrivedAtMs: Long, val fromPairedKiosk: Boolean)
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
    /**
     * When the last live frame from either source reached [handleTelemetryFrame] (monotonic), or 0.
     * Unlike [lastServerTelemetryAtMs] it isn't cleared when a socket closes, so
     * [isMotorSoftwareUnreachable] gives a link that drops and comes back its grace.
     */
    @Volatile
    private var lastLiveFrameAtMs: Long = 0L
    /** From when [isMotorSoftwareUnreachable] counts its startup grace: [start] (monotonic). */
    @Volatile
    private var motorStatusSinceMs: Long = monotonicNowMs()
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

    /** Tests only: runs after each read of the active session's sets, before it is published. */
    @Volatile
    internal var afterSessionSetsReadForTest: (suspend () -> Unit)? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        motorStatusSinceMs = monotonicNowMs()

        // The daemon boots on HANDLES, whatever it was told before a restart: on each new local
        // connection, its first frame decides whether to send the attachment again.
        localDaemon.onTelemetryAccessory = { frame, firstOfConnection, previous ->
            if (firstOfConnection) motorAccessoryGate.restoreAfterReconnect(frame.accessory, previous)
            // Across a reconnect the change isn't another client's (e.g. a restart to HANDLES).
            motorAccessoryGate.noteReported(frame.accessory, if (firstOfConnection) null else previous)
        }
        // Read before the off-Tonal hold's first replay on each socket: never a cleared hold first while one shows.
        localDaemon.offTonalShownCheck = { offTonalShown() }
        localDaemon.start()

        synchronized(managedJobs) {
            managedJobs += scope.launch {
                localDaemon.connected.collect { connected ->
                    _uiStateFlow.update {
                        it.copy(
                            localFailSafeConnected = connected,
                            daemonConnected = if (it.syncMode == SyncMode.STANDALONE) connected else it.daemonConnected,
                            // A daemon that comes back may be another version: its /health says again.
                            compositeModesSupported = connected && it.compositeModesSupported
                        )
                    }
                    if (connected) {
                        val ws = localDaemon.currentSocket()
                        val health = localDaemon.fetchDirectHealth()
                        if (health != null) {
                            noteDirectHoldSupport(ws, health)
                            applyDaemonHealth(health)
                        } else {
                            noteDaemonHealthUnread()
                        }
                        scheduleLaunchRestoreIfPending()
                        if (prefs.experimentalModesEnabled || experimentalSyncPending.get()) {
                            syncExperimentalModesToDaemon(reportFailure = false)
                        }
                    }
                }
            }

            managedJobs += scope.launch {
                // The kiosk hides the Auto-Complete countdown (and its ✕) while the hardware is
                // disconnected, so stop it here too: no countdown runs, starts or fires unseen.
                // Back after a drop, or first up after a restart, the motor may not have the
                // attachment of the step shown.
                var wasConnected = false
                _uiStateFlow.map { it.hardwareConnected }.distinctUntilChanged().collect { connected ->
                    // Up now, or up until now: see motorLinkExpected.
                    if (connected || wasConnected) motorLinkSeenAtMs = monotonicNowMs()
                    if (!connected) {
                        interruptAutoComplete()
                        // Nothing to send it over now; the next reconnect decides again.
                        synchronized(telemetryLock) { pendingAttachmentResend = null }
                        releaseHeldServerExerciseAfterGrace()
                    } else if (wasConnected) {
                        resendAttachmentAfterReconnect()
                    } else {
                        declareAttachmentOnFirstConnect()
                    }
                    if (connected) wasConnected = true
                }
            }

            managedJobs += scope.launch {
                // Frames that stop emit nothing, so the "motor software not responding" state is
                // checked on a timer. A StateFlow: the screen only hears about changes.
                while (true) {
                    _motorUnreachableFlow.value = isMotorSoftwareUnreachable()
                    delay(MOTOR_UNREACHABLE_CHECK_MS)
                }
            }

            managedJobs += scope.launch {
                // Locked: no step is shown, so no attachment is declared (see declareAccessory).
                _uiStateFlow.map { it.authRequired }.distinctUntilChanged().collect { locked ->
                    if (locked && localDaemon.accessoryDeclaration().first) {
                        synchronized(telemetryLock) { declareAccessory(null) }
                    }
                }
            }

            managedJobs += scope.launch {
                localDaemon.localTelemetryFrames.collect { (frame, receivedNanoTime) ->
                    lastLocalTelemetryAtMs = monotonicNowMs()
                    val receivedAtMs = nanoTimeToMonotonicMs(receivedNanoTime)
                    // Also while the server's frames are the ones shown (handleTelemetryFrame skips
                    // this one then): the daemon reading the weight on closes the rep prompt.
                    if (frame.weightEnabled) synchronized(telemetryLock) { dismissRepPromptLocked() }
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
                                // The daemon's motor board link is down: the weight state isn't live.
                                put("link_lost", frame.linkLost)
                                frame.motorState?.let { put("motor_state", it) }
                                put("start_point_moved", frame.startPointMoved)
                            }
                        )
                    )
                    val ui = _uiStateFlow.value
                    val serverStalled = (monotonicNowMs() - lastServerTelemetryAtMs) > 500L
                    if (ui.syncMode == SyncMode.STANDALONE || !ui.wsConnected || !ui.daemonConnected || serverStalled) {
                        handleTelemetryFrame(frame, TelemetrySource.LOCAL, arrivedAtMs = receivedAtMs)
                    }
                    cloudSyncManager.forwardTelemetry(frame)
                }
            }

            managedJobs += scope.launch {
                localDaemon.localSafety.collect { event ->
                    handleSafetyEvent(event)
                    // A held button press is no cutout: don't have the companion show one.
                    if (HeldButtonPressMatcher.heldPressMessage(event.reason) != null) return@collect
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
                        // A press the daemon held engaged nothing: no engage request, the rep prompt stays.
                        "toggle_weight" -> if (!ev.heldByDaemon) noteHandleToggle()
                    }
                }
            }

            managedJobs += scope.launch {
                localDaemon.localErrors.collect { errMsg ->
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(errMsg))
                }
            }

            managedJobs += scope.launch {
                // The active session's sets, read as soon as it is active (recentSessions only gets a
                // new session at its first logged set or a full refresh) and again as sets change.
                combine(
                    _uiStateFlow.map { it.sessionState.activeSessionId }.distinctUntilChanged(),
                    _setsLoggedFlow,
                    _sessionSetsNoted
                ) { sessionId, _, noted -> sessionId to noted }.collectLatest { (sessionId, noted) ->
                    if (sessionId == null) return@collectLatest
                    val session = runCatchingCancellable { localDb.getSessionWithLogs(sessionId) }.getOrNull()
                        ?: return@collectLatest
                    afterSessionSetsReadForTest?.invoke()
                    _uiStateFlow.update {
                        // Checked inside the update, against the state it replaces: cancelling this read can
                        // come after it has returned
                        if (_sessionSetsNoted.value != noted) it
                        else it.copy(sessionSets = SessionSets(sessionId, session.setLogs))
                    }
                }
            }

            managedJobs += scope.launch {
                // Per-lifter preferences follow the active lifter however it changes (profile switch,
                // Work-In rotation, Companion, server sync)
                _uiStateFlow.map { it.activeUser?.id }.distinctUntilChanged().collect { uid -> followActiveLifter(uid) }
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
        synchronized(telemetryLock) {
            dropUnadmittedQueuedStartLocked()
            // No more reads of a database closed below, nor an AUTO weight loaded or announced after it
            rememberedReadRetry?.cancel()
            autoWeightHolds.clear()
            autoReadsWanted.clear()
            autoSetLiftedUnread.clear()
            autoWeightAnnounced = null
        }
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
        restTimerJob = null
        musicPollJob = null
        prBannerJob = null
        val closingWs = synchronized(serverSocketLock) {
            wsPingJob?.cancel()
            wsPingJob = null
            val ws = serverWs
            serverWs = null
            ws
        }
        closingWs?.close(1000, "App stopping")
        forgetServerTelemetry()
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
        synchronized(prefs) {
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
        val cancelledWs = synchronized(serverSocketLock) {
            wsPingJob?.cancel()
            wsPingJob = null
            val ws = serverWs
            serverWs = null
            ws
        }
        cancelledWs?.cancel()
        // The cancelled socket's onFailure no longer finds it current, so it won't do this.
        forgetServerTelemetry()
        // Another server's sessions: its first session_state is not a change from this one's.
        synchronized(telemetryLock) { lastServerSessionId = null }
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

    internal fun builtInExerciseCatalog(): BuiltInExerciseCatalog? = exerciseCatalogJson?.let {
        ExerciseCatalog.load(it, exerciseLegacySeedJson)
    }

    private suspend fun ensureLocalDatabaseReady() {
        if (localDbInitialized) return
        val seedJson = seedCatalogJson ?: "{}"
        val catalog = exerciseCatalogJson?.let { json ->
            runCatching { ExerciseCatalog.load(json, exerciseLegacySeedJson) }
                .onFailure { t ->
                    runCatching { android.util.Log.e("SwonalRepo", "Exercise catalog unreadable: ${t.message}", t) }
                }
                .getOrNull()
        }
        // Every start: brings the built-in exercises up to the bundled catalog (see ExerciseCatalogReconciler).
        val report = localEngine.initialize(
            seedJson,
            includeDemoUsersAndRoutines = true,
            catalog = catalog,
            catalogInsertsDirty = hasRemoteSync()
        )
        report?.let { r ->
            runCatching {
                if (r.errors.isNotEmpty()) {
                    android.util.Log.e("SwonalRepo", "Exercise catalog not applied: ${r.errors.joinToString("; ")}")
                } else if (r.inserted + r.updated + r.linked > 0 || r.skipped.isNotEmpty()) {
                    android.util.Log.i(
                        "SwonalRepo",
                        "Exercise catalog: ${r.inserted} added, ${r.updated} updated, ${r.linked} linked, " +
                            "${r.newer} newer, skipped ${r.skipped}"
                    )
                }
            }
        }
        importLegacyScreenPrefs()
        localDbInitialized = true
    }

    /**
     * Moves Workout Screen layouts saved by older builds in SharedPreferences into the profiles
     * ([SwonalDatabase.importLegacyScreenPrefs]), then removes the moved entries. An entry is only
     * removed once the database has it (or a newer value), so a failed move is tried again next start.
     * Runs as the database is first made ready, before sync starts.
     */
    private suspend fun importLegacyScreenPrefs() {
        runCatching {
            val legacy = prefs.workoutLayoutJsonByUser()
            if (legacy.isEmpty()) return
            val done = localDb.importLegacyScreenPrefs(legacy)
            done.forEach { prefs.setWorkoutLayoutJson(it, null) }
        }.onFailure { t ->
            runCatching { android.util.Log.w("SwonalRepo", "Workout Screen layouts not moved yet: ${t.message}") }
        }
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
        beforeLockCheckDoneForTest?.invoke()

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
        launchRestoreReady = true
        scheduleLaunchRestoreIfPending()

        // 2. Start or stop optional background Home / Cloud Server sync without blocking offline lifting
        cloudSyncManager.startOrReconfigure()
        // Refresh any paired clip that was bound during the earlier hydration updates.
        _uiStateFlow.update { it.copy(syncEpoch = cloudSyncManager.lifecycleEpoch) }
        if (usesServerControlSocket()) {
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
                            launchRestoreReady = true
                            scheduleLaunchRestoreIfPending()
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

    /** A local video import changes only the exercise list, including while the kiosk is locked. */
    internal suspend fun refreshExerciseMedia() {
        val exercises = localEngine.listExercises()
        _uiStateFlow.update { it.copy(exercises = exercises, exercisesLoaded = true) }
        runCatching {
            if (exercises.isNotEmpty()) prefs.cachedExercisesJson = SwonalJson.encodeToString(exercises)
        }
    }

    suspend fun refreshAppState() {
        runCatching {
            ensureLocalDatabaseReady()
            val daemonOk = localDaemon.connected.value || _uiStateFlow.value.daemonConnected
            val saveMark = userSaveMark()
            val state = localEngine.getAppState(daemonConnected = daemonOk)
            val dirty = runCatching { localDb.countDirtySyncRows() }.getOrDefault(0)
            afterRefreshSnapshotForTest?.invoke()
            // The session, the selection and the daemon link are read as the update applies, not from
            // the reads above: a session made active, an exercise picked or switched to (a step
            // advance, another client's change), or a server daemon_status while those ran is newer
            // and must not be written over.
            _uiStateFlow.update {
                val users = mergeRefreshedUsers(state.users, it.users, usersSavedSince(saveMark))
                it.copy(
                    daemonConnected = localDaemon.connected.value || it.daemonConnected,
                    users = users,
                    // Published with the users and the session (as in the initial state), so no state shows a
                    // lifter or Work-In partner without their Silent Mode setting; a deleted profile leaves the map.
                    // A setting change published before this update applies moves silentModeRevision, so the update
                    // is redone with a fresh read; one published after it overwrites this update's value anyway.
                    silentModeByUser = silentModeFor(users),
                    exercises = state.exercises,
                    exercisesLoaded = true,
                    templates = state.templates,
                    // The engine's state now, as the session mirror reads it.
                    sessionState = localEngine.getSessionState(),
                    // Keep a selection even when its exercise is gone from the library: swapping in
                    // another one would log the next set against it. activeExercise is then null and
                    // the kiosk says the movement is missing. Only pick a default when nothing is
                    // selected.
                    activeExerciseId = it.activeExerciseId
                        ?: state.sessionState.activeExerciseId
                        ?: state.exercises.firstOrNull()?.id,
                    // Data refreshes (including background sync) do not authorize an unlock.
                    pendingSyncCount = dirty
                )
            }
            // A refresh follows sync pulls, restores and imports, which can bring in sets.
            _setsLoggedFlow.update { it + 1 }
            noteActiveLifterShown(_uiStateFlow.value.activeUser?.id)
            refreshAutoCompleteSettings(state.users)
            refreshRestTimerSettings(state.users)
            refreshScreenPrefs()
            refreshThemeLibrary()
            // Every lifter's default, so starting another lifter's routine or a partner rotation
            // resolves their attachment without waiting for them to become the active user first.
            loadPreferredAccessories(state.users.map { it.id })
            // Every lifter's remembered settings too, for the same reason: a lifter switch's commit
            // resolves the incoming lifter's remembered attachment from it without loading anything.
            loadRememberedSettings()
            val activeUid = _uiStateFlow.value.activeUser?.id
            if (!activeUid.isNullOrBlank()) {
                runCatching { localEngine.refreshPausedWorkout(activeUid) }
            }
            if (activeUid != null) {
                refreshUserScopedData(activeUid)
            }
            runCatching {
                val publishedUsers = _uiStateFlow.value.users
                if (publishedUsers.isNotEmpty()) {
                    prefs.cachedUsersJson = SwonalJson.encodeToString(publishedUsers)
                }
                if (state.exercises.isNotEmpty()) {
                    prefs.cachedExercisesJson = SwonalJson.encodeToString(state.exercises)
                }
            }
        }
    }

    /** Unit tests only: runs in [refreshAppState] after its reads, before it updates the screen state. */
    @Volatile
    internal var afterRefreshSnapshotForTest: (suspend () -> Unit)? = null

    /** Unit tests only: runs in [bootstrapAndConnect] while [KioskUiState.authChecking] is true, before it finishes. */
    @Volatile
    internal var beforeLockCheckDoneForTest: (suspend () -> Unit)? = null

    private suspend fun refreshDaemonHealth() {
        val ws = localDaemon.currentSocket()
        val health = localDaemon.fetchDirectHealth()?.also { noteDirectHoldSupport(ws, it) }
            ?: runCatching {
                if (prefs.syncMode == SyncMode.SERVER_SYNC && prefs.syncServerUrl.isNotBlank()) api.getDaemonHealth() else null
            }.getOrNull()
        if (health != null) applyDaemonHealth(health) else noteDaemonHealthUnread()
    }

    /** No `/health` could be read: mode picks don't combine until a read says `composite_modes: true` (or one is shown). */
    private fun noteDaemonHealthUnread() = _uiStateFlow.update { it.copy(compositeModesSupported = false) }

    /**
     * The direct daemon socket whose daemon's `/health` was last read while that socket was open, and
     * whether it reported the button-engage hold ([DaemonHealth.stepLoadHold]); null until one was. A daemon
     * without the command ignores the hold, so a held step weight is never sent again for it
     * ([resendHeldStepWeightLocked]): the kiosk then sends it once, as on `main`. Per socket, so a
     * daemon restarted on another version is asked again.
     */
    @Volatile
    private var holdSupport: HoldSupport? = null

    /** What the `/health` of the daemon on [ws] said: whether it holds button engages. One value, written at once. */
    private class HoldSupport(val ws: WebSocket, val supported: Boolean)

    /** [health], fetched directly from the daemon while [ws] was its open socket: notes whether it holds button engages. */
    private fun noteDirectHoldSupport(ws: WebSocket?, health: DaemonHealth) {
        if (ws == null || localDaemon.currentSocket() !== ws) return
        holdSupport = HoldSupport(ws, supported = health.stepLoadHold != null)
    }

    private val holdSupportProbing = AtomicBoolean(false)
    @Volatile
    private var holdSupportProbedAtMs = 0L

    /**
     * Reads the daemon's `/health` again for [ws] when no read for it got through (a busy daemon just after a restart,
     * or a reconnect the connection collector didn't see): one at a time, at most every [HOLD_SUPPORT_PROBE_MS]. Only
     * while a held step weight waits for a resend, so a daemon without the command is asked once per socket.
     */
    private fun probeHoldSupport(ws: WebSocket, nowMs: Long) {
        if (holdSupport?.ws === ws || nowMs - holdSupportProbedAtMs < HOLD_SUPPORT_PROBE_MS) return
        if (!holdSupportProbing.compareAndSet(false, true)) return
        holdSupportProbedAtMs = nowMs
        // Atomic: started even if the scope is cancelled first, so the finally always clears the flag.
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                localDaemon.fetchDirectHealth()?.let { noteDirectHoldSupport(ws, it) }
            } finally {
                holdSupportProbing.set(false)
            }
        }
    }

    /**
     * Unit tests only: the motor range a `/health` reply gives, instead of [WeightLimits.fromDaemon]. Tests written
     * for the 5-200 lb range before per-model limits keep that range with it (their scenarios are about other things).
     */
    @Volatile
    internal var weightLimitsFromHealthForTest: ((DaemonHealth) -> WeightLimits)? = null

    private fun applyDaemonHealth(health: DaemonHealth) {
        val limits = weightLimitsFromHealthForTest?.invoke(health) ?: WeightLimits.fromDaemon(health)
        val previous = _uiStateFlow.value.weightLimits
        _uiStateFlow.update {
            it.copy(
                isMockMode = health.mockMode,
                weightLimits = limits,
                machineModel = health.machineModel,
                compositeModesSupported = health.compositeModes == true
            )
        }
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

    private fun usesServerControlSocket(): Boolean = hasApiClientOverride && hasRemoteSync()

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

    /**
     * Shows [userId]'s Auto-Adjust setting if they are still active. Dropped when the lifter toggled it while
     * it was read, so a stale read never overwrites the newer toggle on screen.
     */
    private suspend fun publishAutoAdjustFor(userId: String) {
        val version = autoAdjustToggleVersion.get()
        val autoAdjust = autoAdjustFor(userId)
        _uiStateFlow.update {
            if (it.activeUser?.id == userId && autoAdjustToggleVersion.get() == version) {
                it.copy(autoAdjustWeights = autoAdjust)
            } else {
                it
            }
        }
    }

    /**
     * The lifter shown is now [uid], however it changed: shows their Auto-Adjust setting. A held AUTO step of theirs
     * that now waits only on their records gets a run of reads: the retries read the records of the lifter shown
     * only, so a Work-In partner's step held while the screen still showed the lifter before can have found nothing
     * to read and ended its run, held at the lowest weight with no give-up.
     */
    private suspend fun followActiveLifter(uid: String?) {
        if (uid != null) {
            publishAutoAdjustFor(uid)
            synchronized(telemetryLock) { if (recordsAwaitedLocked() == uid) retryRememberedReadLocked() }
        }
        // A switch drops it itself; this covers the rest.
        clearCoachAnswerOfAnotherLifter()
    }

    /** Tests only: what the lifter-shown observer runs when the lifter shown changes ([followActiveLifter]). */
    internal suspend fun followActiveLifterForTest(uid: String?) = followActiveLifter(uid)

    private suspend fun refreshUserScopedData(userId: String) {
        publishAutoAdjustFor(userId)
        runCatchingCancellable { readPrs(userId) }.onSuccess { prs -> publishPrs(userId, prs) }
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

    /** Tests only: runs in [refreshOverload] once the hint for exerciseId is read, before it is shown. */
    @Volatile
    internal var afterOverloadReadForTest: (suspend (exerciseId: String) -> Unit)? = null

    private suspend fun refreshOverload(userId: String, exerciseId: String) {
        val read = runCatching { localEngine.getOverloadSuggestion(userId, exerciseId, _uiStateFlow.value.weightLimits) }
        afterOverloadReadForTest?.invoke(exerciseId)
        // Shown only while its lifter and exercise still are (checked against the state each update
        // replaces): a late read for the exercise left meanwhile never replaces the new one's hint.
        read
            .onSuccess { sug ->
                _uiStateFlow.update {
                    if (it.activeUser?.id == userId && it.activeExercise?.id == exerciseId) it.copy(overloadSuggestion = sug) else it
                }
            }
            .onFailure {
                _uiStateFlow.update {
                    if (it.activeUser?.id == userId && it.activeExercise?.id == exerciseId) it.copy(overloadSuggestion = null) else it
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
        val server = prefs.serverUrl
        val wsUrl = SwonalPreferences.toWebSocketUrl(server)
        val reqBuilder = Request.Builder().url(wsUrl)
        api.buildAuthHeaders(reqBuilder, prefs.serverUrl)
        synchronized(serverSocketLock) {
            if (!started.get() || serverWs != null) return
            serverWs = api.okHttpClient.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    val isCurrent = synchronized(serverSocketLock) { started.get() && serverWs === ws }
                    if (!isCurrent) {
                        ws.close(1000, "Stale socket")
                        return
                    }
                    lastServerFrameAtMs = System.currentTimeMillis()
                    // The server's first session_state on this socket is news, whatever it said before.
                    synchronized(telemetryLock) { lastServerExerciseId = null }
                    _uiStateFlow.update { it.copy(wsConnected = true) }
                    startServerPingLoop(ws)
                    scope.launch {
                        refreshAppState()
                        refreshDaemonHealth()
                        scheduleLaunchRestoreIfPending()
                    }
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    lastServerFrameAtMs = System.currentTimeMillis()
                    val msg = WsMessageParser.parse(text) ?: return
                    if (msg is WsInboundMessage.SessionStateUpdate && (ws !== serverWs || server != prefs.serverUrl)) return
                    handleServerWsMessage(msg, ws)
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    ws.close(1000, null)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    val dropped = synchronized(serverSocketLock) {
                        if (serverWs === ws) {
                            serverWs = null
                            wsPingJob?.cancel()
                            wsPingJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (dropped) {
                        forgetServerTelemetry()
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
                    val dropped = synchronized(serverSocketLock) {
                        if (serverWs === ws) {
                            serverWs = null
                            wsPingJob?.cancel()
                            wsPingJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (dropped) {
                        forgetServerTelemetry()
                        _uiStateFlow.update { it.copy(wsConnected = false) }
                    }
                }
            })
        }
    }

    /**
     * The server socket closed (or the kiosk dropped it: a watchdog, new settings, [stop]): its last
     * frame no longer counts as fresh, even once a new socket opens (wsConnected is set there before
     * the server's daemon_status resets the stamp). Nor does it say what the motor has on the next socket.
     */
    private fun forgetServerTelemetry() {
        synchronized(frameAdmissionLock) {
            lastServerTelemetryAtMs = 0L
            lastReconciledServerFrame = null
            lastServerLiveFrame = null
        }
    }

    private fun startServerPingLoop(targetWs: WebSocket) {
        synchronized(serverSocketLock) {
            if (!started.get() || serverWs !== targetWs) return
            wsPingJob?.cancel()
            wsPingJob = scope.launch(Dispatchers.IO) {
                while (isActive && _uiStateFlow.value.wsConnected) {
                    if (synchronized(serverSocketLock) { serverWs !== targetWs }) break
                    val now = System.currentTimeMillis()
                    // Cancel half-open server socket within 2.5s so local fail-safe takes over immediately
                    if (lastServerFrameAtMs > 0L && now - lastServerFrameAtMs > 2500L) {
                        val dropped = synchronized(serverSocketLock) {
                            if (serverWs === targetWs) {
                                serverWs = null
                                targetWs
                            } else {
                                null
                            }
                        }
                        if (dropped != null) {
                            dropped.cancel()
                            forgetServerTelemetry()
                            _uiStateFlow.update { it.copy(wsConnected = false) }
                        }
                        break
                    }
                    synchronized(telemetryLock) { retryPendingWorkInStop() }
                    if (isUiAliveForWatchdog()) {
                        sendWs(buildJsonObject { put("type", "ping") })
                    }
                    delay(1500L)
                }
            }
        }
    }

    private fun retryPendingWorkInStop() {
        if (!hasRemoteSync() || _uiStateFlow.value.authRequired || !prefs.hasPendingWorkInStop(prefs.syncServerUrl)) return
        val ws = serverWs ?: return
        val configured = Request.Builder().url(SwonalPreferences.toWebSocketUrl(prefs.syncServerUrl)).build().url
        if (ws.request().url == configured) ws.send("""{"type":"set_partner_mode","enabled":false}""")
    }

    private fun sendWs(payload: JsonObject): Boolean {
        if (!_uiStateFlow.value.wsConnected) return false
        val ws = serverWs ?: return false
        return ws.send(SwonalJson.encodeToString(payload))
    }

    private fun canSendMotorViaServer(): Boolean =
        _uiStateFlow.value.wsConnected && _uiStateFlow.value.daemonConnected && serverWs != null

    /** [via]: the server socket [msg] came on. */
    private fun handleServerWsMessage(msg: WsInboundMessage, via: WebSocket? = null) {
        when (msg) {
            WsInboundMessage.Pong -> Unit
            is WsInboundMessage.DaemonStatus -> {
                // Under the frame admission lock, so an engage either finished before this status or
                // sees its effect: frames from before it no longer count as fresh, and on a connect
                // nothing is admitted on server telemetry until a frame from after it is reconciled.
                synchronized(frameAdmissionLock) {
                    lastServerTelemetryAtMs = 0L
                    lastReconciledServerFrame = null
                    // Nor does a frame from before it say what the motor has now.
                    lastServerLiveFrame = null
                    // Its daemon link went or came back, maybe to another daemon: a weight sent before it is no load
                    // to step from once a frame from after this shows the motor's ([tapBaseLocked]).
                    retireTapBaseFrom(via ?: serverWs)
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
                    lastServerLiveFrame = msg.frame
                    handleTelemetryFrame(msg.frame, TelemetrySource.SERVER, fromPairedKiosk = msg.fromPairedKiosk) {
                        noteServerDaemonAccessory(msg.frame)
                    }
                }
            }
            is WsInboundMessage.SessionStateUpdate -> {
                val prevUser = _uiStateFlow.value.sessionState.activeUserId
                applyServerSessionState(msg.state, prevUser)
                if (msg.state.activeUserId.isNotBlank() && msg.state.activeUserId != prevUser) {
                    scope.launch { refreshUserScopedData(msg.state.activeUserId) }
                }
            }
            is WsInboundMessage.WorkoutQueued -> {
                _uiStateFlow.update {
                    it.copy(sessionState = it.sessionState.copy(queuedWorkout = msg.workout))
                }
            }
            is WsInboundMessage.Safety -> {
                // Paired only on the current socket, and only with a press on that same socket: a closing one's late
                // events never mark the new one's presses, nor does its held press mark a press on its replacement.
                if (via == null || via === serverWs) serverHeldPresses.onSafetyEvent(msg.event.reason, monotonicNowMs(), via)
                handleSafetyEvent(msg.event)
            }
            is WsInboundMessage.Handle -> {
                val held = (via == null || via === serverWs) && serverHeldPresses.isHeldToggle(msg.event.action, monotonicNowMs(), via)
                if (msg.event.action == "spotify_next") {
                    refreshMusicNow()
                } else if (msg.event.action == "toggle_weight" && !held) {
                    // A press the daemon held engaged nothing: no engage request, the rep prompt stays.
                    noteHandleToggle()
                }
            }
            is WsInboundMessage.ServerError -> {
                // The server relays the daemon's replies to all of its clients: a refused load is
                // matched against this kiosk's own sends on this socket (handleLoadRefusal). A
                // refusal of this kiosk's unflagged weight (the lifter's own pick, which the server
                // forwards flagged: refused by its own engaged check, or by the daemon with ENGAGED or
                // LINK_LOST) starts no backoff and owes nothing, and the lifter is told. A
                // refusal the server marks with any origin (its own Work-In rotation weight's,
                // "server", or another /ws client's set_weight, "other-client") answers no send of
                // this kiosk's: nothing is matched, owed or shown. The kiosk's own sends' refusals
                // come to it unmarked.
                if (msg.origin != null) {
                    Unit
                } else if (msg.isLoadRefusal && via != null && takeUnflaggedWeightRefusal(via, msg)) {
                    val text = if (msg.code == LOAD_REFUSED_LINK_LOST) LIFTER_WEIGHT_MOTOR_LINK else msg.message
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(text))
                } else if (msg.isLoadRefusal && via != null) {
                    handleLoadRefusal(via, viaLocal = false, msg.command.orEmpty(), msg.code.orEmpty())
                } else {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg.message))
                }
            }
            is WsInboundMessage.SetLogged -> {
                _setsLoggedFlow.update { it + 1 }
                val current = _uiStateFlow.value
                if (SetRepTracker.isLoggedForCurrentSet(
                        msg.setLog.sessionId, msg.setLog.exerciseId,
                        current.sessionState.activeSessionId, current.activeExercise?.id
                    )
                ) {
                    // Another client logged the current set: its held reps are used up, and so is a held AUTO
                    // weight of its lifter's for the step shown, if that is the set logged
                    // ([dropHeldLoadOfLoggedSetLocked])
                    synchronized(telemetryLock) {
                        resetSetRepsLocked()
                        _uiStateFlow.value.currentStep
                            ?.takeIf { it.exerciseId == msg.setLog.exerciseId && it.setNumber == msg.setLog.setNumber }
                            ?.let { dropHeldLoadOfLoggedSetLocked(msg.setLog.userId, it) }
                    }
                }
                val uid = _uiStateFlow.value.activeUser?.id
                if (uid != null) {
                    scope.launch {
                        runCatching { api.getPrs(uid) }.onSuccess { prs -> publishPrs(uid, prs) }
                    }
                }
            }
            is WsInboundMessage.PartnerRotated -> {
                // Read as the message arrives, before the refresh: a change asked for meanwhile wins.
                // So does any asked for before it that hasn't applied yet (a newer request than the
                // last one applied): a pick may still be waiting for the weight to go off, or have seen
                // it off but not yet run its next check, for as long as the daemon takes to disable.
                // Claiming the next change number would drop that pick without a word, so the
                // remembered weight isn't loaded at all then and the rotation's own (PR-based) weight
                // stands. That also skips it after a request that never applies (an abandoned pick, a
                // launch restore that gave its claim back or that a hand change took over after its
                // claim), until the next change applies.
                var changeSeqAtRotation = 0L
                var changePending = false
                synchronized(telemetryLock) {
                    changeSeqAtRotation = exerciseChangeSeq.get()
                    changePending = changeSeqAtRotation != appliedExerciseChangeSeq
                }
                val rotatedTo = msg.userId
                // A Work-In rotation is the lifters taking over: the launch restore never moves the screen after it.
                if (rotatedTo.isNotBlank()) markLaunchRestoreTakenOver()
                scope.launch {
                    refreshAppState()
                    beforeRotatedPartnerLoadForTest?.invoke()
                    if (rotatedTo.isNotBlank() && !changePending) {
                        loadRotatedPartnerFreeLiftWeight(rotatedTo, msg.exerciseId, changeSeqAtRotation)
                    }
                }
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
            // The server stored it with a new profile revision: a sync pull brings it in, last writer wins,
            // and the screen applies it once the weight is off.
            is WsInboundMessage.ScreenPrefsUpdated -> cloudSyncManager.requestDebouncedSync()
            is WsInboundMessage.Unknown -> Unit
        }
    }

    /**
     * A server session_state: its session fields are taken as they come, and in Free Lift the
     * exercise it names is shown, but only for a real change from another client (the server's
     * exercise changed since its last state, or its lifter isn't the kiosk's), never for an echo
     * of what the kiosk already has, and never under load. While the weight may be on
     * ([serverExerciseHeldNow]) the shown exercise stays and the server's is held
     * ([heldServerExercise]) until a fresh live frame shows it off, or the no-motor grace passes
     * with no link back ([releaseHeldServerExerciseAfterGrace]). A switch it makes, now or then, is a change
     * request like a pick ([exerciseChangeSeq]): a newer one wins either way, and an echo claims
     * nothing, so a logged step's advance (which needs the seq it was logged at) isn't superseded by one.
     * The lifter it names is taken as before (a lifter switch is allowed under load). A state whose
     * session differs from the one the server named before ([lastServerSessionId]) and from the one
     * shown ends the set shown ([resetSetRepsLocked]), so its reps are never logged into that
     * session; the server's first session, a repeat of it, or none leaves the set alone.
     */
    private fun applyServerSessionState(received: SharedSessionState, kioskUserId: String) {
        synchronized(telemetryLock) {
            val server = prefs.syncServerUrl
            val state = if (hasRemoteSync() && prefs.hasPendingWorkInStop(server)) {
                if (!received.partnerModeEnabled) prefs.setPendingWorkInStop(server, false)
                received.copy(partnerModeEnabled = false)
            } else received
            val local = localEngine.getSessionState()
            if (state.partnerModeEnabled || local.partnerModeEnabled) {
                localEngine.applyServerWorkIn(state)
                if (local.activeUserId != state.activeUserId && state.activeUserId.isNotBlank()) {
                    scope.launch { localEngine.persistCurrentActiveUser() }
                }
            }
            val (engine, engineLifterRevision) = localEngine.sessionStateWithLifterRevision()
            serverLifterOverlay = if (state.activeUserId != engine.activeUserId) state to engine else null
            serverLifterOverlayRevision = engineLifterRevision
            val serverEx = state.activeExerciseId?.takeIf { it.isNotBlank() }
            val realChange = serverEx != lastServerExerciseId ||
                (state.activeUserId.isNotBlank() && state.activeUserId != kioskUserId)
            lastServerExerciseId = serverEx
            val ui = _uiStateFlow.value
            val switchTo = serverEx?.takeIf { realChange && ui.routineSteps.isEmpty() && it != ui.activeExerciseId }
            if (realChange) heldServerExercise = null
            // Another session made active on the server (another client's start) ends the set shown,
            // whether its exercise switches now or is held below: the set key has no session, so the
            // held reps would otherwise be logged into the new session. Only a change of the
            // server's own session counts ([lastServerSessionId]), from one it named to another, as
            // the web client's isWorkoutEnded: not the first one it names (a first Free Lift session
            // keeps the reps), not a repeat of the same one (each reconnect, or any other change on
            // the server, resends it), and not the kiosk's copy differing from it (the session
            // mirror writes the local engine's session there). A state naming no session leaves the
            // set alone, and so does one naming the session shown.
            val serverSession = state.activeSessionId
            val prevServerSession = lastServerSessionId
            if (serverSession != null) lastServerSessionId = serverSession
            if (serverSession != null && prevServerSession != null && serverSession != prevServerSession &&
                serverSession != ui.sessionState.activeSessionId
            ) {
                resetSetRepsLocked()
            }
            if (switchTo != null && serverExerciseHeldNow()) {
                _uiStateFlow.update { it.copy(sessionState = state) }
                heldServerExercise = HeldServerExercise(switchTo, exerciseChangeSeq.incrementAndGet())
                return
            }
            val request = if (switchTo != null) exerciseChangeSeq.incrementAndGet() else 0L
            var switched = false
            _uiStateFlow.update { st ->
                switched = switchTo != null && st.routineSteps.isEmpty()
                st.copy(sessionState = state, activeExerciseId = if (switched) switchTo else st.activeExerciseId)
            }
            if (switched) {
                appliedExerciseChangeSeq = request
                // The daemon holds button engages as soon as an off-Tonal move shows, not on the next frame's check.
                syncOffTonalHoldLocked()
            }
        }
    }

    /**
     * Called under [telemetryLock] for each live frame: shows the exercise a server session_state
     * named while the weight may have been on ([applyServerSessionState]), once a fresh frame reads
     * it off with the board link up, unless another change was asked for since (or a routine
     * started). A server frame's own timestamp is stamped after this runs, so after a stall the
     * first one shows it on the next frame.
     */
    private fun applyHeldServerExercise() {
        val held = heldServerExercise ?: return
        if (exerciseChangeSeq.get() != held.changeSeq) {
            heldServerExercise = null
            return
        }
        if (serverExerciseHeldNow()) return
        heldServerExercise = null
        var switched = false
        _uiStateFlow.update { st ->
            switched = st.routineSteps.isEmpty()
            if (switched) st.copy(activeExerciseId = held.exerciseId) else st
        }
        if (switched) {
            appliedExerciseChangeSeq = held.changeSeq
            // As it shows, with this frame (the frame's own check ran before it): see applyServerSessionState.
            syncOffTonalHoldLocked()
        }
    }

    /**
     * Whether another client's exercise change waits for the motor board link: the daemon reports
     * it down ([motorBoardLinkLost]) while a motor is still expected ([motorLinkExpected]). The
     * last frame's `link_lost` stays shown once its link goes away, so past the no-motor grace it
     * holds nothing, as with no motor at all.
     */
    private fun heldForBoardLink(): Boolean = motorLinkExpected() && motorBoardLinkLost()

    /**
     * Whether another client's exercise change waits now ([applyServerSessionState]): the weight
     * may be on ([loadBlockedNow]), the board link is down ([heldForBoardLink]), or no fresh frame
     * reads it off ([motorFramesStale]), all only while a motor is expected ([motorLinkExpected]).
     * Past the no-motor grace with no link the last frame stays shown, "on" or `link_lost` alike,
     * and no frame comes to clear it, so it holds nothing, as with no motor at all; showing the
     * exercise then sends nothing, and the attachment of the step shown is resent once a link is
     * back and the weight reads off. The kiosk's own checks still read that frame
     * ([isWeightCurrentlyEngaged]).
     */
    private fun serverExerciseHeldNow(): Boolean =
        motorLinkExpected() && (loadBlockedNow() || heldForBoardLink() || motorFramesStale(monotonicNowMs()))

    /**
     * Whether Side 1 -> Side 2 waits now: it has the lifter turn around or swap hands, so unlike another step
     * change it isn't let through once the motor's links have been gone for longer than their grace. With a motor
     * link seen this run (as for [attachmentChangeUntold]), or a daemon on this Tonal that should answer, it always
     * takes a current reading that the weight is off ([workoutScreenMayChange]).
     */
    private fun sideSwitchHeldNow(): Boolean =
        loadBlockedNow() || serverExerciseHeldNow() ||
            ((motorLinkSeenAtMs > 0L || localDaemonExpected()) && !workoutScreenMayChange())

    /** For tests: the exercise a server session_state named that waits for the weight to go off, if any. */
    internal fun heldServerExerciseForTest(): String? = synchronized(telemetryLock) { heldServerExercise?.exerciseId }

    /** For tests: handle one local daemon frame on the caller's thread, as the local telemetry collector does. */
    internal fun handleLocalTelemetryFrame(frame: TelemetryFrame) = handleTelemetryFrame(frame, TelemetrySource.LOCAL)

    /**
     * For tests: handle one message from the Swonal server on the caller's thread, as its socket does. [via]: the
     * socket it came on; null passes as the current one, and pairs held presses only with other null-socket messages.
     */
    internal fun handleServerMessageForTest(msg: WsInboundMessage, via: WebSocket? = null) = handleServerWsMessage(msg, via)

    /** Makes [ws] the current server socket, as [openServerSocket] does, without a connection. */
    internal fun setServerSocketForTest(ws: WebSocket?) {
        serverWs = ws
    }

    /** Unit tests only: runs once a frame's arrival is stamped, before it takes [frameAdmissionLock]; no locks held. */
    @Volatile
    internal var afterFrameArrivedForTest: ((TelemetryFrame) -> Unit)? = null

    /** Unit tests only: runs once an Auto-Complete countdown ran out, before its log checks it is still current; no locks held. */
    @Volatile
    internal var beforeAutoCompleteLogForTest: (() -> Unit)? = null

    /** Unit tests only: runs once that log's guard accepted the fire, under [telemetryLock], before the count is read. */
    @Volatile
    internal var afterAutoCompleteGuardForTest: (() -> Unit)? = null

    /** Unit tests only: runs once a log took its snapshot (its guard, if any, accepted it), outside [telemetryLock], before the count is read. */
    @Volatile
    internal var afterLogSnapshotForTest: (() -> Unit)? = null

    /** Unit tests only: runs once a rep prompt's release was awaited, before the prompt opens. */
    @Volatile
    internal var beforeRepPromptForTest: (() -> Unit)? = null

    /**
     * Unit tests only: runs as a reconciled server frame is about to retry a Companion's owed step, after its freshness
     * check and before it takes [telemetryLock] (only [frameAdmissionLock] held).
     */
    @Volatile
    internal var beforeOwedStepRetryLockForTest: (() -> Unit)? = null

    /**
     * [live] false: a server frame replayed from the server's cache. It is shown, but plays no cues,
     * isn't reconciled and doesn't stamp lastServerTelemetryAtMs, so nothing is admitted on it.
     */
    private fun handleTelemetryFrame(
        frame: TelemetryFrame,
        source: TelemetrySource,
        live: Boolean = true,
        arrivedAtMs: Long = monotonicNowMs(),
        fromPairedKiosk: Boolean = false,
        beforeFlush: (() -> Unit)? = null
    ) {
        if (live) lastLiveFrameAtMs = arrivedAtMs
        afterFrameArrivedForTest?.invoke(frame)
        synchronized(frameAdmissionLock) { handleTelemetryFrameLocked(frame, source, live, beforeFlush, arrivedAtMs, fromPairedKiosk) }
    }

    private fun handleTelemetryFrameLocked(
        frame: TelemetryFrame,
        source: TelemetrySource,
        live: Boolean,
        beforeFlush: (() -> Unit)?,
        arrivedAtMs: Long,
        fromPairedKiosk: Boolean
    ) {
        var shouldAutoLogReps: Int? = null
        var shouldAutoLogClaim: SetClaim? = null
        var shouldAutoLogCount: CountedLift? = null
        var shouldAutoLogTap: SetTap? = null
        var autoCompleteFire: AutoCompleteFire? = null
        var frameSourceSwitched = false

        synchronized(telemetryLock) {
            val sourceSwitched = (activeTelemetrySource != TelemetrySource.NONE && activeTelemetrySource != source)
            frameSourceSwitched = sourceSwitched
            activeTelemetrySource = source

            val wasEnabled = prevWeightEnabled
            val oldReps = prevRepCount

            // Set before the frame's weight state is visible, cleared once its timestamp is stamped.
            if (source == TelemetrySource.SERVER && live) reconcilingServerFrame = true

            // Before _telemetryFlow so collectors of either flow see this frame's set count. A frame
            // the server replays from its cache (not [live]) can be the startup default or out of
            // date, so it never counts reps for the current set.
            val ui = _uiStateFlow.value
            // Corrected count (board + the lifter's adjustment) and set generation before this frame,
            // for the rep cue below.
            val repsBefore = setRepTracker.setReps
            val generationBefore = setRepTracker.generation
            // A paused set goes on from its held count at the same load: in Free Lift until it is logged, on a
            // routine step while below its target. Off the Tonal a later engagement's count replaces it, as in Free
            // Lift on a one-side move: the next engagement may be the other side, and 10 + 10 is not a set of 20.
            val continueBelow = when {
                OffTonal.isOffTonal(ui.activeExercise) -> null
                ui.currentStep != null -> repCueTarget(ui)
                SidesLabel.sidesOf(ui.activeExercise) == ExerciseFields.SIDES_ONE_SIDE -> null
                else -> Int.MAX_VALUE
            }
            // Before this frame's reps: the one that turns the weight on can bring the rep that reaches the target.
            val paused = continueBelow != null && repsBefore in 1 until continueBelow
            val setReps = if (live) setRepTracker.onFrame(
                frame.repCount, setKeyOf(ui), frame.weightEnabled, continueBelow,
                frame.targetWeightLb, frame.profileMode, frame.modifierPct
            ) else setRepTracker.setReps
            if (live) {
                val clock = assistedRepClockForTest
                assistedRepTracker.onFrame(
                    frame.weightEnabled, frame.linkLost, frame.targetWeightLb, frame.profileMode,
                    frame.motorBaseWeightLb, frame.spottedWeightLb, setRepTracker.countedReps,
                    setRepTracker.generation, setRepTracker.countId, if (clock == null) arrivedAtMs else clock(),
                    setRepTracker.carriedReps
                )
            }
            // The count and the lifter's correction in it together (a later engagement's first rep
            // clears the correction, SetRepTracker.onFrame): never a new count with an old "· 3 ADDED".
            publishSetRepsLocked()
            if (frame.weightEnabled) weightOnFramesSeen.incrementAndGet()
            _telemetryFlow.value = frame
            // The daemon's own mode is shown now, not a pick no link carried.
            if (modeShownUnsent != null) modeShownUnsent = null
            // Any frame reading the weight on, live or not: closing the prompt only uncovers WEIGHT OFF.
            if (frame.weightEnabled) dismissRepPromptLocked()
            noteFrameForLaunchRestoreLocked(frame, live)
            // The daemon holds button engages while an off-Tonal exercise is shown (sent only on a change).
            syncOffTonalHoldLocked()
            // Not on a frame the server replays from its cache: it may predate a daemon restart.
            if (live) {
                settleTapBase(arrivedAtMs, source)
                retireShownWeightSend(frame, source, arrivedAtMs)
                resendPendingAttachment(frame, sourceSwitched)
                // A Companion's step load: its attachment before its weight (owedWeight), as a step's.
                deliverOwedRemoteAttachment(frame, sourceSwitched)
                deliverOwedWeight(frame, sourceSwitched, arrivedAtMs)
                settleRemoteStepLoad(frame, live = true)
                resendHeldStepWeightLocked(frame, sourceSwitched, arrivedAtMs)
                applyHeldServerExercise()
                keepOffTonalAtLowestLocked(frame)
            }
            _vbtFlow.value = vbtTracker.update(frame)

            if (live && !wasEnabled && frame.weightEnabled) onEngageLocked()
            if (live) noteLiftRepsLocked(frame, oldReps, wasEnabled)
            if (live && wasEnabled && !frame.weightEnabled) onReleaseLocked(frame, ui, setReps)
            // Suppress edge-triggered cues & auto-log when transitioning between server WS & local fail-safe
            // so a stale cached frame on reconnect can never jump resistance mid-lift.
            if (!sourceSwitched && live) {
                if (!wasEnabled && frame.weightEnabled) {
                    // The board's own latch on a handle press the daemon refused and is turning off: no engage cue.
                    heldPressLatchQuiet = frame.heldPressConfirming
                    if (!heldPressLatchQuiet) _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.WEIGHT_ENGAGE))
                } else if (wasEnabled && !frame.weightEnabled) {
                    // That latch going off again (the daemon's disengage for the refused press): no weight-off cue either.
                    // Only after a quiet engage, so an engage that did play its cue (a latch frame sent before the daemon
                    // took up the press) still gets its weight-off cue.
                    val quiet = heldPressLatchQuiet
                    heldPressLatchQuiet = false
                    if (!quiet) {
                        _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.WEIGHT_DISENGAGE))
                        weightOffCueAtMs = monotonicNowMs()
                    }
                    val step = ui.currentStep
                    val stepKey = "${ui.sessionState.activeSessionId}:${ui.currentStepIdx}:${step?.exerciseId}"
                    // The V1 board already reads 0 in this disengage frame: use the held set count.
                    val autoReps = step?.takeIf { it.targetSeconds==null || it.targetReps>1 }?.let { SetRepTracker.autoLogReps(setReps, it.targetReps) }
                    // With the Auto-Complete Set timer on, a release starts its (cancelable) countdown instead.
                    if (ui.autoCompleteTimerSec == 0 && finishHolds == 0 && autoReps != null && stepKey != lastAutoLoggedStepKey) {
                        lastAutoLoggedStepKey = stepKey
                        shouldAutoLogReps = autoReps
                        shouldAutoLogClaim = syncSetRepKey(ui).let { it.claim.copy(held = AssistedRepTracker.split(it.reps, it.lighterReps, it.lighterVolumeLb)) }
                        // The lift released with the count those reps are (this release's, or an earlier
                        // one's when this re-grip counted nothing), taken now: the log is at its load, also
                        // if another lift has counted or been released by the time it runs (a busy wait)
                        shouldAutoLogCount = countedLiftLocked()
                        // In this block, before the log is launched: no tap lands between the count it
                        // takes and the refusal (see adjustSetReps).
                        releaseLogClaim = shouldAutoLogClaim
                        publishSetRepsLocked()
                        // What was logged so far: a log of this set that ends the claim first is quiet.
                        shouldAutoLogTap = SetTap(setKeyOf(ui), committedSetSeq.get(), null)
                    }
                }
                if (frame.repCount > oldReps) {
                    // This frame may have started a new set: then it counts from 0.
                    val previousReps = if (setRepTracker.generation == generationBefore) repsBefore else 0
                    val cue = RepCuePolicy.cueFor(previousReps, setReps, repCueTarget(ui))
                    _effectsFlow.tryEmit(KioskEffect.PlayCue(repCueSound(cue)))
                }
                autoCompleteFire = updateAutoCompleteTimer(frame, paused)
            }

            if (live) {
                prevWeightEnabled = frame.weightEnabled
                prevRepCount = frame.repCount
                // Quiet only from a quiet engage to its own weight off within the daemon's confirmation: never past a frame
                // reading off, a source switch, or a frame the daemon no longer marks (a confirmation that ended with the
                // latch on is a cutout, and the weight off that later ends it is no longer the press's).
                if (!frame.weightEnabled || !frame.heldPressConfirming || sourceSwitched) heldPressLatchQuiet = false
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
                lastReconciledServerFrame = ReconciledServerFrame(frame, arrivedAtMs, fromPairedKiosk)
                lastServerTelemetryAtMs = monotonicNowMs()
                reconcilingServerFrame = false
            }
        }
        // Whether this reconciled server frame came in fresh and after the last engage request. Its stamp (above) is
        // the time it was reconciled, so a frame held up behind the locks would pass as fresh on the stamp alone
        // while a newer frame, maybe reading the weight on, still waits behind it.
        fun reconciledFrameFresh() = (monotonicNowMs() - arrivedAtMs) in 0L..MotorAccessoryGate.TELEMETRY_FRESH_MS &&
            arrivedAtMs > lastEngageRequestAtMs()
        // A held screen change is checked again only on a fresh frame; a late one leaves it for the next frame.
        if (source == TelemetrySource.SERVER && !frame.weightEnabled && reconciledFrameFresh()) {
            _serverFrameReconciledFlow.tryEmit(Unit)
        }
        // A server frame's "off" confirms nothing until its timestamp is stamped (above), so a Companion's owed
        // step attachment (and its weight, which waits for it) found no send on it then: tried again now, under the
        // same gates, still before any newer frame (frameAdmissionLock). Only on a fresh frame
        // ([reconciledFrameFresh]); a late one leaves the step owed for the next frame. Checked again once
        // telemetryLock is held: the wait for it can make the frame late too.
        if (source == TelemetrySource.SERVER && !frame.weightEnabled && remoteStepLoad?.accessory != null &&
            reconciledFrameFresh()
        ) {
            beforeOwedStepRetryLockForTest?.invoke()
            synchronized(telemetryLock) {
                if (reconciledFrameFresh()) {
                    deliverOwedRemoteAttachment(frame, frameSourceSwitched)
                    deliverOwedWeight(frame, frameSourceSwitched, arrivedAtMs)
                    settleRemoteStepLoad(frame, live = true)
                }
            }
        }
        if (!frame.weightEnabled) flushPendingMotorAccessory()
        if (!frame.weightEnabled) scheduleLaunchRestoreIfPending()

        val repsToLog = shouldAutoLogReps
        val claimToLog = shouldAutoLogClaim
        val countToLog = shouldAutoLogCount
        val tapToLog = shouldAutoLogTap
        val fired = autoCompleteFire
        if (repsToLog != null && claimToLog != null) {
            // Bound to the set and workout the reps were counted in: either can change before this runs.
            val setChanged = "The set changed before it was auto-logged. Nothing was logged."
            scope.launch {
                // Whether the log handed off to its retry, which then ends the release log instead.
                var retried = false
                try {
                    logCompletedSetInternal(
                        repsToLog,
                        claim = claimToLog,
                        setChangedMessage = setChanged,
                        quietIfLoggedSince = tapToLog,
                        repsCount = countToLog,
                        // Another log is running (e.g. a phone's set for a partner, [logRemoteSet]): wait
                        // for it like a tap does, then log this release. Not twice if that log was this
                        // set: it used the set up (a new generation), so the claim no longer matches,
                        // and nothing is said either, since the set was logged.
                        onBusy = {
                            retried = true
                            scope.launch {
                                try {
                                    logCompletedSetInternal(
                                        repsToLog,
                                        waitIfBusy = true,
                                        claim = claimToLog,
                                        setChangedMessage = setChanged,
                                        quietIfLoggedSince = tapToLog,
                                        repsCount = countToLog
                                    )
                                } finally {
                                    endReleaseLog(claimToLog)
                                    afterLogSetBusyRetryForTest?.invoke()
                                }
                            }
                        }
                    )
                } finally {
                    if (!retried) endReleaseLog(claimToLog)
                }
            }
        } else if (fired != null) {
            // Exactly what the "Complete & Log Set" button does, but only if the countdown is still
            // current once this log owns the set-log lock (checked atomically with claiming it), and
            // skipped (re-armed) if another log holds it.
            // The guard also drops it (and re-arms) if the kiosk got locked in the meantime.
            // It never asks "No reps counted": with nothing held (e.g. a −1 to 0 just after it ran
            // out) it logs nothing and re-arms the timer, so a +1 back gets a fresh countdown, unless
            // a ✕ came after this log took the fire (the ✕ wins).
            // The claim is the set the countdown ran out for, checked again where the count is read
            // (and before the write): a set that ended after the guard (Reset Reps from the phone,
            // say) logs nothing, quietly as the guard would, and never the next set's +1.
            scope.launch {
                beforeAutoCompleteLogForTest?.invoke()
                logCompletedSetInternal(
                    guard = { ui, frame ->
                        consumeAutoCompleteFire(fired, ui, frame).also { if (it) afterAutoCompleteGuardForTest?.invoke() }
                    },
                    onBusy = { rearmAutoCompleteIfPending(fired) },
                    askIfNoneCounted = false,
                    rearmIfNoneCounted = true,
                    claim = SetClaim(fired.setGeneration, fired.sessionId),
                    setChangedMessage = null
                )
            }
        }
    }

    /**
     * The log after a countdown ran out happens a moment later: go ahead only if it is still the
     * same lifter, exercise, step and weight, and nothing (✕, a rep, a reset) happened since.
     * If something else changed it, re-arm the timer so the new context gets its own countdown.
     *
     * [ui] and [frame] are the snapshot the log will use, so what is checked is what is logged.
     * [logCompletedSetInternal] takes it inside the same [telemetryLock] block this runs in, so no
     * frame, step or exercise change or safety event can land between the snapshot and the check.
     */
    private fun consumeAutoCompleteFire(
        fired: AutoCompleteFire,
        ui: KioskUiState,
        frame: TelemetryFrame
    ): Boolean = synchronized(telemetryLock) {
        if (autoCompleteFired != fired) return@synchronized false // cancelled, or already handled
        autoCompleteFired = null
        // A workout is finishing: its reps are not a next set (they are discarded once it's done).
        if (finishHolds > 0) return@synchronized false
        // Locked (or still checking the lock), a safety cutout, or the hardware disconnected since
        // it ran out (the disconnect can land before its collector interrupts the timer): drop it,
        // and re-arm so that once unlocked / cleared / reconnected the set gets a fresh countdown.
        if (ui.authRequired || ui.authChecking || ui.safetyEvent != null || !ui.hardwareConnected) {
            autoCompleteTimer.rearm()
            return@synchronized false
        }
        // Also check the weight state: the frame that turned it back on may have been a source
        // switch, which the timer skips, so the generation alone wouldn't catch it. And the set:
        // one that ended since (Reset Reps, say) before a frame told the timer is not this fire's,
        // and a +1 tapped on the next set must not be logged by it.
        val current = autoCompleteTimer.generation == fired.generation &&
            frame.weightEnabled == fired.weightOn &&
            setRepTracker.generation == fired.setGeneration &&
            autoCompleteKeys(ui, frame) == fired.keys
        if (!current) autoCompleteTimer.rearm()
        current
    }

    /** Another log was already running: don't leave this fire stranded (suppressed until the next rep). */
    private fun rearmAutoCompleteIfPending(fired: AutoCompleteFire) = synchronized(telemetryLock) {
        if (autoCompleteFired == fired) {
            autoCompleteFired = null
            autoCompleteTimer.rearm()
        }
    }

    /**
     * Call under [telemetryLock], in the same block as the change that makes it stale (another
     * exercise or step, a safety event, a timer setting): drops a countdown fire that hasn't been
     * logged yet and re-arms the timer, so the new context gets its own countdown. The guard
     * ([consumeAutoCompleteFire]) takes the same lock, so it ran before the change or finds no fire.
     */
    private fun dropPendingAutoCompleteFire() {
        if (autoCompleteFired != null) {
            autoCompleteFired = null
            autoCompleteTimer.rearm()
        }
    }

    /**
     * A routine step's set: the run (the step list, by identity), the step index, its exercise and
     * every lifter it was logged for while held (a Work-In partner rotated to logs their own set
     * there, and the rotation can come back to an earlier lifter). [message] is what a log tapped
     * while it is held is told: why it is held (unless that was the motor and a link is up again,
     * see [logCompletedSetInternal]).
     */
    private class LoggedStep(
        val steps: List<RoutineStep>,
        val idx: Int,
        val exerciseId: String?,
        val userIds: Set<String>,
        val message: String
    ) {
        /** Shown with that lifter active, so a log now would log the same set again. */
        fun isShownIn(ui: KioskUiState): Boolean = isShownFor(ui, ui.activeUser?.id)

        /** Shown, and logged for [lifterId]: a set logged for them on this step now would be the same set again. */
        fun isShownFor(ui: KioskUiState, lifterId: String?): Boolean =
            ui.routineSteps === steps && ui.currentStepIdx == idx && ui.activeExerciseId == exerciseId &&
                lifterId in userIds
    }

    /**
     * What an Auto-Complete countdown belonged to when it ran out, including the set
     * ([SetRepTracker.generation]) and workout session whose count it logs (its log's [SetClaim]).
     */
    private data class AutoCompleteFire(
        val generation: Long,
        val keys: Pair<String, String>,
        val weightOn: Boolean,
        val setGeneration: Long,
        val sessionId: String?
    )

    /**
     * (setKey, contextKey) for [AutoCompleteSetTimer.onFrame]: who is lifting what, and with
     * which settings. A different lifter or exercise is a new set; a different session,
     * routine step, weight or mode restarts the countdown.
     */
    private fun autoCompleteKeys(ui: KioskUiState, frame: TelemetryFrame): Pair<String, String> {
        val setKey = "${ui.activeUser?.id}|${ui.activeExercise?.id}"
        val contextKey = listOf(
            ui.sessionState.activeSessionId,
            ui.activeTemplateName,
            ui.currentStepIdx,
            frame.targetWeightLb,
            frame.profileMode,
            frame.modifierPct
        ).joinToString("|")
        return setKey to contextKey
    }

    /**
     * Called under [telemetryLock] for every frame, after [setRepTracker] has seen it. Returns
     * non-null when the countdown just ran out.
     *
     * The countdown's reps are the board's held count ([SetRepTracker.countedReps]), not the
     * lifter's +1 / −1 correction: a tap is not a rep (the timer reads each new rep as the end of a
     * cable cycle, and a drop as a reset), so a +1 never re-arms a countdown held off by a ✕ and a
     * −1 never reads as a reset. A tap restarts a running countdown instead ([adjustSetReps]). One
     * exception, so that with the timer on a set the board counted nothing for still logs by itself:
     * turning the weight off with a count held only by hand ([SetRepTracker.setReps] > 0) starts the
     * weight-off countdown as a counted set's would ([AutoCompleteSetTimer.onFrame]'s `heldReps`).
     * And a set taken back to 0 by hand runs no countdown until a +1 brings a rep back.
     * The log the countdown makes stores the corrected count. [paused]: before this frame the set was
     * one a re-grip goes on with (Free Lift, or short of its step's target).
     */
    private fun updateAutoCompleteTimer(frame: TelemetryFrame, paused: Boolean): AutoCompleteFire? {
        val ui = _uiStateFlow.value
        // Off while locked, while the lock state is still being checked at startup, during a
        // safety cutout, while a workout is finishing, while the hardware shows as disconnected
        // (the countdown is hidden then), with no exercise selected, or on a step whose set is
        // already logged and waiting to advance (it would log nothing).
        val seconds = if ((ui.currentStep?.targetSeconds!=null && ui.currentStep?.targetReps==1) || ui.authRequired || ui.authChecking || ui.safetyEvent != null ||
            finishHolds > 0 || !ui.hardwareConnected || ui.activeExercise == null ||
            loggedAwaitingAdvance?.isShownIn(ui) == true
        ) {
            0
        } else {
            ui.autoCompleteTimerSec
        }
        val keys = autoCompleteKeys(ui, frame)
        val now = AutoCompleteSetTimer.nowMs()
        val fire = autoCompleteTimer.onFrame(
            now, frame, keys.first, keys.second, seconds,
            repCount = setRepTracker.countedReps,
            heldReps = setRepTracker.setReps,
            setGeneration = setRepTracker.generation,
            paused = paused
        )
        val countdown = autoCompleteTimer.countdown

        if (countdown != null) {
            val remaining = countdown.secondsRemaining(now)
            if (remaining != autoCompleteTickSec) {
                if (remaining in 1..3 && remaining < autoCompleteTickSec) {
                    _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.COUNTDOWN_TICK))
                }
                autoCompleteTickSec = remaining
            }
        } else {
            autoCompleteTickSec = 0
        }
        if (countdown != ui.autoCompleteCountdown) {
            _uiStateFlow.update { it.copy(autoCompleteCountdown = countdown) }
        }
        if (!fire) return null
        return AutoCompleteFire(
            autoCompleteTimer.generation, keys, frame.weightEnabled, setRepTracker.generation,
            ui.sessionState.activeSessionId
        ).also { autoCompleteFired = it }
    }

    /**
     * The hardware disconnected: stop the countdown (a pending fire is dropped by the generation
     * check) and hide it. Published under the lock so a frame can't interleave and leave the UI
     * and the timer disagreeing. Once reconnected, a fresh, full countdown starts as usual.
     */
    private fun interruptAutoComplete() {
        synchronized(telemetryLock) {
            autoCompleteTimer.interrupt()
            autoCompleteTickSec = 0
            _uiStateFlow.update { it.copy(autoCompleteCountdown = null) }
        }
    }

    /**
     * The +1 / −1 buttons on COMPLETED REPS: add a rep the board missed (short moves such as a calf
     * raise), or take back one it counted by mistake, without stopping the set. Corrects the current
     * set's held count ([SetRepTracker.adjust]); the correction ends with the set (logged, reset, a
     * lifter, step or exercise change, a Work-In rotation, a set logged elsewhere) or when a later
     * engagement's reps replace the count. Refused below 0, above [SetRepsPolicy.MAX_REPS] and while
     * the kiosk is locked.
     *
     * Changes only the count. Nothing goes to the motor, and nothing is logged here: the corrected
     * count is what the next log stores, and what the weight-off auto-log compares with the step's
     * target when the weight next turns off. Plays no rep cue (it isn't a rep the board counted). A
     * running Auto-Complete countdown restarts, as for a counted rep, so the lifter has its full time
     * to finish correcting; a ✕ still holds it off. A tap never starts a countdown by itself: with
     * the timer on, a set counted only by hand starts it when the weight turns off
     * ([updateAutoCompleteTimer]).
     *
     * Also refused while the weight-off auto-log for this set is queued or running
     * ([releaseLogClaim]): it logs the count taken at the release, so a tap then would show and be
     * dropped. Once that log completes or gives up, taps work again (the next set's, or this one's
     * if it wasn't logged).
     *
     * @return whether the tap was accepted (false: nothing changed).
     */
    fun adjustSetReps(delta: Int): Boolean {
        val ui = _uiStateFlow.value
        if (ui.authRequired || ui.authChecking) return false
        synchronized(telemetryLock) {
            // Applies a lifter, step or exercise change no frame has seen yet: the tap is for the set shown.
            syncSetRepKey(_uiStateFlow.value)
            if (releaseLogPendingLocked()) return false
            if (!setRepTracker.adjust(delta)) return false
            // A −1 past the full reps takes a lighter one for good (a +1 is full); a mid-lift log's share drops with it
            val dropped = if (delta < 0) assistedRepTracker.trimTo(setRepTracker.generation, setRepTracker.setReps) else 0
            if (setRepTracker.generation == consumedRepsGeneration) consumedLighterReps -= dropped
            // With the weight on, a count of this engagement corrected by hand is this lift's (a set
            // the board counted nothing for is remembered at release, as a counted one): not a held
            // count from an earlier engagement, which a re-grip that counted nothing doesn't own.
            // Only a note for remembered settings; nothing goes to the motor.
            if (prevWeightEnabled && !setRepTracker.heldFromEarlierEngagement) repsCountedThisLift = true
            publishSetRepsLocked()
            if (autoCompleteTimer.countdown != null) interruptAutoComplete()
            return true
        }
    }

    /**
     * Whether the weight-off auto-log queued for the set shown is still to complete or give up
     * ([releaseLogClaim]). One for a set that has ended since (a new generation) no longer counts:
     * its claim no longer matches, so it logs nothing and leaves the new set alone. Under [telemetryLock].
     */
    private fun releaseLogPendingLocked(): Boolean =
        releaseLogClaim?.generation == setRepTracker.generation

    /** The release log for [claim] completed or gave up: −1 / +1 work again. */
    private fun endReleaseLog(claim: SetClaim) {
        synchronized(telemetryLock) {
            if (releaseLogClaim !== claim) return
            releaseLogClaim = null
            publishSetRepsLocked()
        }
    }

    /** The countdown's ✕ button: stop it for this set (the next rep re-arms it). */
    fun cancelAutoComplete() {
        synchronized(telemetryLock) { cancelAutoCompleteLocked() }
    }

    /**
     * [cancelAutoComplete] for a caller that already holds [telemetryLock]. Takes no other lock and
     * never suspends. Returns [AutoCompleteSetTimer.cancels] after this cancel, for
     * [AutoCompleteSetTimer.rearmUnlessCancelledSince].
     */
    private fun cancelAutoCompleteLocked(): Long {
        autoCompleteTimer.cancel()
        autoCompleteTickSec = 0
        autoCompleteFired = null
        _uiStateFlow.update { it.copy(autoCompleteCountdown = null) }
        return autoCompleteTimer.cancels
    }

    fun setAutoCompleteTimerSec(seconds: Int) {
        if (_uiStateFlow.value.authRequired) return
        val uid = _uiStateFlow.value.activeUser?.id ?: return
        val normalized = AutoCompleteSetTimer.normalizeSeconds(seconds)
        val thisEdit = synchronized(autoCompleteSettingEdits) {
            val edit = (autoCompleteSettingEdits[uid] ?: 0L) + 1L
            autoCompleteSettingEdits[uid] = edit
            autoCompletePendingSaves[uid] = (autoCompletePendingSaves[uid] ?: 0) + 1
            autoCompleteLatestChoice[uid] = normalized
            edit
        }
        publishAutoCompleteTimerSec(uid, normalized)
        scope.launch {
            try {
                autoCompleteSaveMutex.withLock {
                    // Two quick taps launch two saves that could finish out of order; each one
                    // writes the latest choice, so whichever runs last stores the right value.
                    val latest = synchronized(autoCompleteSettingEdits) { autoCompleteLatestChoice[uid] } ?: normalized
                    val err = runCatching { localEngine.setAutoCompleteTimerSec(uid, latest) }.exceptionOrNull()
                    if (err != null) {
                        // Show (and run) what is actually stored, not the choice that failed to save;
                        // unless a newer choice was made since, whose own save comes after this one.
                        // Unreadable: Off, the safe value.
                        val stored = runCatching { localEngine.getAutoCompleteTimerSec(uid) }.getOrNull() ?: 0
                        synchronized(autoCompleteSettingEdits) {
                            if (autoCompleteSettingEdits[uid] == thisEdit) {
                                autoCompleteLatestChoice[uid] = stored
                                publishAutoCompleteTimerSec(uid, stored)
                            }
                        }
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Failed to save timer setting"))
                    }
                }
            } finally {
                synchronized(autoCompleteSettingEdits) {
                    val stillSaving = (autoCompletePendingSaves[uid] ?: 1) - 1
                    if (stillSaving > 0) autoCompletePendingSaves[uid] = stillSaving else autoCompletePendingSaves.remove(uid)
                }
            }
        }
    }

    /**
     * Publishes a lifter's timer setting and drops a countdown fire that hasn't been logged yet, in
     * one [telemetryLock] block: a fire that ran out just before the change (e.g. to Off) must not
     * log. [consumeAutoCompleteFire] takes the same lock, so it either ran before this (that log
     * was already under way) or finds no fire; a re-armed countdown uses the new value.
     */
    private fun publishAutoCompleteTimerSec(uid: String, seconds: Int) {
        synchronized(telemetryLock) {
            _uiStateFlow.update {
                it.copy(autoCompleteTimerSecByUser = it.autoCompleteTimerSecByUser + (uid to seconds))
            }
            dropPendingAutoCompleteFire()
        }
    }

    private suspend fun refreshAutoCompleteSettings(users: List<User>) {
        val (editsBefore, savingBefore) = synchronized(autoCompleteSettingEdits) {
            HashMap(autoCompleteSettingEdits) to HashSet(autoCompletePendingSaves.keys)
        }
        val byUser = users.associate { u ->
            u.id to (runCatching { localEngine.getAutoCompleteTimerSec(u.id) }.getOrNull() ?: 0)
        }
        synchronized(autoCompleteSettingEdits) {
            _uiStateFlow.update { state ->
                // A choice that was still being saved when we started, or was made while we were
                // reading, wins over the (possibly older) stored value we just read. Saves only
                // start with an edit, so "no save pending at the start and no edit since" means
                // the stored value is current.
                val merged = HashMap(byUser)
                for (uid in autoCompleteSettingEdits.keys) {
                    if (uid in savingBefore || editsBefore[uid] != autoCompleteSettingEdits[uid]) {
                        state.autoCompleteTimerSecByUser[uid]?.let { merged[uid] = it }
                    }
                }
                state.copy(autoCompleteTimerSecByUser = merged)
            }
        }
    }

    /** Turns the active lifter's rest timer On or Off (Off: no countdown after a logged set). */
    fun setRestTimerEnabled(enabled: Boolean) = updateRestTimerPrefs(RestTimerEdit(enabled = enabled))

    /**
     * The active lifter's Default Rest: Free Lift's rest and a new builder block's rest (0 = none).
     * [forUserId]: the profile the picker was opened for; the choice is refused (false) unless it
     * is still the active lifter, so it can't land on a lifter switched to meanwhile.
     */
    fun setDefaultRestSec(seconds: Int, forUserId: String? = null): Boolean =
        updateRestTimerPrefs(RestTimerEdit(defaultSec = RestTimerSettings.normalizeSeconds(seconds)), forUserId)

    /**
     * Applies [edit] (one setting) to the active lifter's rest-timer settings, shows it at once and
     * saves it. Only the settings changed are saved; the other keeps what is stored, even if what
     * is shown for it is still the default (not read yet, or its read failed). Saves run one at a
     * time and each writes the latest choices, so the last tap wins; a failed save shows what is
     * stored again. Takes effect on the next logged set; a running rest is left alone. Returns
     * false, saving nothing, when locked, with no lifter, or when [forUserId] isn't the active lifter.
     */
    private fun updateRestTimerPrefs(edit: RestTimerEdit, forUserId: String? = null): Boolean {
        if (_uiStateFlow.value.authRequired) return false
        val uid = _uiStateFlow.value.activeUser?.id ?: return false
        if (forUserId != null && forUserId != uid) return false
        val (thisEdit, chosen) = synchronized(restTimerSettingEdits) {
            val pending = (restTimerLatestChoice[uid] ?: RestTimerEdit()).then(edit)
            val editNo = (restTimerSettingEdits[uid] ?: 0L) + 1L
            restTimerSettingEdits[uid] = editNo
            restTimerFieldEdits[uid] = (restTimerFieldEdits[uid] ?: RestTimerEditSeq()).after(edit)
            restTimerPendingSaves[uid] = (restTimerPendingSaves[uid] ?: 0) + 1
            restTimerLatestChoice[uid] = pending
            _uiStateFlow.update {
                val shown = it.restTimerPrefsByUser[uid] ?: RestTimerPrefs()
                it.copy(restTimerPrefsByUser = it.restTimerPrefsByUser + (uid to edit.applyTo(shown)))
            }
            editNo to pending
        }
        scope.launch {
            try {
                restTimerSaveMutex.withLock {
                    val latest = synchronized(restTimerSettingEdits) { restTimerLatestChoice[uid] } ?: chosen
                    val err = runCatchingCancellable {
                        latest.enabled?.let { localEngine.setRestTimerEnabled(uid, it) }
                        latest.defaultSec?.let { localEngine.setDefaultRestSec(uid, it) }
                    }.exceptionOrNull()
                    if (err != null) {
                        val stored = runCatchingCancellable { localEngine.getRestTimerPrefs(uid) }.getOrNull()
                        synchronized(restTimerSettingEdits) {
                            if (restTimerSettingEdits[uid] == thisEdit) {
                                // Nothing left to save: what is stored stands (or what was shown, unreadable).
                                restTimerLatestChoice[uid] = RestTimerEdit()
                                if (stored != null) {
                                    _uiStateFlow.update { it.copy(restTimerPrefsByUser = it.restTimerPrefsByUser + (uid to stored)) }
                                }
                            }
                        }
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(err.message ?: "Failed to save rest timer setting"))
                    }
                }
            } finally {
                synchronized(restTimerSettingEdits) {
                    val stillSaving = (restTimerPendingSaves[uid] ?: 1) - 1
                    if (stillSaving > 0) {
                        restTimerPendingSaves[uid] = stillSaving
                    } else {
                        restTimerPendingSaves.remove(uid)
                        // Nothing in flight: the next edit starts from what is shown (and stored).
                        restTimerLatestChoice.remove(uid)
                    }
                }
            }
        }
        return true
    }

    /**
     * Reads every lifter's stored rest-timer settings. Per setting, a choice still saving (or made
     * meanwhile) wins over what was read. A lifter whose read failed keeps what is shown (nothing
     * shown: the defaults, which no save writes back unless the lifter changes that setting). A
     * profile not in [users] (made after the list was taken) keeps what is shown while it is still
     * a profile: its setting may have been saved during the reads. Internal for tests.
     */
    internal suspend fun refreshRestTimerSettings(users: List<User>) {
        val (fieldEditsBefore, pendingBefore) = synchronized(restTimerSettingEdits) {
            HashMap(restTimerFieldEdits) to HashMap(restTimerLatestChoice)
        }
        val byUser: Map<String, RestTimerPrefs?> = users.associate { u ->
            u.id to runCatchingCancellable { localEngine.getRestTimerPrefs(u.id) }.getOrNull()
        }
        synchronized(restTimerSettingEdits) {
            _uiStateFlow.update { state ->
                val merged = HashMap<String, RestTimerPrefs>()
                for (u in state.users) {
                    if (u.id !in byUser) state.restTimerPrefsByUser[u.id]?.let { merged[u.id] = it }
                }
                for ((uid, read) in byUser) {
                    val shown = state.restTimerPrefsByUser[uid]
                    if (read == null) {
                        shown?.let { merged[uid] = it }
                        continue
                    }
                    if (shown == null) {
                        merged[uid] = read
                        continue
                    }
                    val before = fieldEditsBefore[uid] ?: RestTimerEditSeq()
                    val now = restTimerFieldEdits[uid] ?: RestTimerEditSeq()
                    val keepEnabled = before.enabled != now.enabled ||
                        pendingBefore[uid]?.enabled != null || restTimerLatestChoice[uid]?.enabled != null
                    val keepDefault = before.defaultSec != now.defaultSec ||
                        pendingBefore[uid]?.defaultSec != null || restTimerLatestChoice[uid]?.defaultSec != null
                    merged[uid] = RestTimerPrefs(
                        enabled = if (keepEnabled) shown.enabled else read.enabled,
                        defaultSec = if (keepDefault) shown.defaultSec else read.defaultSec
                    )
                }
                state.copy(restTimerPrefsByUser = merged)
            }
        }
    }

    /** A change of user, routine step or exercise starts a new set for [setRepTracker]. */
    private fun setKeyOf(ui: KioskUiState): String =
        SetRepTracker.setKeyOf(ui.activeUser?.id, ui.currentStepIdx, ui.activeExerciseId)

    /**
     * The target the rep cues count toward ([RepCuePolicy]), and below which a paused set goes on from its
     * held count ([SetRepTracker.onFrame]): the routine step's, as for the weight-off auto-log. None in Free Lift, nor on a step whose set is already logged and waiting to advance
     * (reps there are not for that set). Called under [telemetryLock].
     */
    private fun repCueTarget(ui: KioskUiState): Int? {
        val step = ui.currentStep ?: return null
        if (loggedAwaitingAdvance?.isShownIn(ui) == true) return null
        // Nor while the log that just saved this step's set is still on its way to advancing.
        val logged = repCuesLoggedSet
        if (logged != null && logged.first == setRepTracker.generation && logged.second.isShownIn(ui)) return null
        return step.targetReps
    }

    private fun repCueSound(cue: RepCuePolicy.RepCue): SwonalSoundEngine.Cue = when (cue) {
        RepCuePolicy.RepCue.REP -> SwonalSoundEngine.Cue.REP_COMPLETE
        RepCuePolicy.RepCue.CLOSING_IN -> SwonalSoundEngine.Cue.REP_CLOSING_IN
        RepCuePolicy.RepCue.TARGET_REACHED -> SwonalSoundEngine.Cue.REP_TARGET_REACHED
    }

    /**
     * The end-of-set sound for a set just logged (set complete, or a new PR), with the music ducked
     * for it. A log right after the weight turned off (the release auto-log, mostly) would otherwise
     * play it on top of the weight-off cue, where the two blur into one; it waits for that cue to end.
     */
    private fun playEndOfSetCue(cue: SwonalSoundEngine.Cue, duckMs: Int) {
        val now = monotonicNowMs()
        val wait = RepCuePolicy.endOfSetCueDelayMs(now, weightOffCueAtMs)
        lastEndOfSetCue = EndOfSetCue(now + wait, cue == SwonalSoundEngine.Cue.PERSONAL_RECORD)
        if (wait <= 0L) {
            _effectsFlow.tryEmit(KioskEffect.PlayCue(cue))
            duckMusicForCue(duckMs)
            return
        }
        scope.launch {
            delay(wait)
            _effectsFlow.tryEmit(KioskEffect.PlayCue(cue))
            duckMusicForCue(duckMs)
        }
    }

    /** When ([monotonicNowMs]) an end-of-set cue starts, and whether it is the PR fanfare. */
    private class EndOfSetCue(val dueAtMs: Long, val pr: Boolean)

    /**
     * Schedules [event]'s award sound ([CelebrationGuard.awardCueOf]) to follow the set's own cue
     * ([RepCuePolicy.awardCueDelayMs]). MainActivity plays it only while the pop-up still shows. It has
     * no music dip of its own: a second dip while one runs would leave the music low. The emit lambda
     * cancels an older card's award sound still waiting before it calls this. Runs under
     * [AwardCelebrations]' lock, so it only launches.
     */
    private fun scheduleAwardCue(event: PrCelebration.Event) {
        awardCueJob = null
        val cue = CelebrationGuard.awardCueOf(event) ?: return
        val last = lastEndOfSetCue
        val wait = RepCuePolicy.awardCueDelayMs(monotonicNowMs(), last?.dueAtMs ?: -1L, last?.pr == true)
        awardCueJob = scope.launch {
            delay(wait)
            // A newer card's cancel may land after the delay: checked under the lock it takes.
            synchronized(awardCueLock) {
                if (isActive) _effectsFlow.tryEmit(KioskEffect.PlayCue(cue))
            }
        }
    }

    /**
     * The set a queued log is for: the tracker's [SetRepTracker.generation] and the workout session
     * when it was queued. The log runs only if both still match (see [logCompletedSetInternal]). Only the
     * weight-off auto-log sets [held]: its count's split, used in place of the tracker's once both match.
     */
    private data class SetClaim(val generation: Long, val sessionId: String?, val held: AssistedRepTracker.Split? = null)

    /**
     * The current set's held count, the claim a log queued for it now carries, and the count's id
     * ([SetRepTracker.countId]), read together with it; with its lighter reps and their volume.
     */
    private data class CurrentSet(val reps: Int, val claim: SetClaim, val countId: Long, val lighterReps: Int, val lighterVolumeLb: Double)

    /**
     * Apply a change of user, routine step or exercise to the held count now instead of on the next
     * telemetry frame, so a log never reads the previous set's count (see [SetRepTracker.onSetKey]).
     */
    private fun syncSetRepKey(ui: KioskUiState = _uiStateFlow.value): CurrentSet =
        synchronized(telemetryLock) {
            val reps = setRepTracker.onSetKey(setKeyOf(ui))
            publishSetRepsLocked()
            val gen = setRepTracker.generation
            CurrentSet(
                reps, SetClaim(gen, ui.sessionState.activeSessionId), setRepTracker.countId,
                assistedRepTracker.lighterRepsFor(gen), assistedRepTracker.lighterVolumeLbFor(gen)
            )
        }

    /**
     * Whether the set [claim] was taken for has ended since: the set shown now (synced first, so a
     * step or exercise change no frame has seen yet counts) has another generation, or the workout
     * ended or was replaced. Never suspends; safe under [telemetryLock].
     */
    private fun setEndedSince(claim: SetClaim): Boolean =
        synchronized(telemetryLock) {
            val ui = _uiStateFlow.value
            syncSetRepKey(ui).claim.generation != claim.generation ||
                !SetRepTracker.isSameWorkout(claim.sessionId, ui.sessionState.activeSessionId)
        }

    /**
     * Start the next set's rep count at 0 (set logged, reps reset, workout ended). The set an open
     * "No reps counted" prompt asks about is used up too (e.g. logged from the companion): the prompt
     * closes ([dismissRepPromptLocked]: it is modal and covers WEIGHT OFF), and a count confirmed in
     * it that has not yet passed its last check is not logged.
     */
    private fun resetSetReps() {
        synchronized(telemetryLock) { resetSetRepsLocked() }
    }

    /** [resetSetReps] for a caller that already holds [telemetryLock]. Takes no other lock and never suspends. */
    private fun resetSetRepsLocked() {
        setRepTracker.reset()
        publishSetRepsLocked()
        dismissRepPromptLocked()
    }

    /** Show the held count ([setRepCountFlow]), the lifter's correction in it, and its lighter reps ([lighterRepsFlow]). Under [telemetryLock]. */
    private fun publishSetRepsLocked() {
        _setRepCountFlow.value = setRepTracker.setReps
        _setRepAdjustmentFlow.value = setRepTracker.adjustment
        _setRepHeldFlow.value = setRepTracker.isHeld
        _setRepReleaseLogPendingFlow.value = releaseLogPendingLocked()
        // Allocates only when what is shown changes (this runs on every frame)
        val lighter = AssistedRepTracker.shownLighter(setRepTracker.setReps, assistedRepTracker.lighterRepsFor(setRepTracker.generation))
        val assist = if (lighter > 0) assistedRepTracker.lighterAssist else null
        val slot = lighter > 0 || assistedRepTracker.frameAssist != null
        val full = setRepTracker.setReps - lighter
        val shown = _lighterRepsFlow.value
        if (shown.fullReps != full || shown.lighterReps != lighter || shown.assist != assist || shown.slot != slot) {
            _lighterRepsFlow.value = AssistedRepTracker.Shown(full, lighter, assist, slot)
        }
    }

    /** Whether [claim] still names the current set: same generation, and the same workout. */
    private fun isClaimCurrent(claim: SetClaim, activeSessionId: String?): Boolean =
        synchronized(telemetryLock) { setRepTracker.generation == claim.generation } &&
            SetRepTracker.isSameWorkout(claim.sessionId, activeSessionId)

    /**
     * When the kiosk last said why the daemon held a button engage ([HeldButtonPressMatcher.heldPressMessage]; the
     * local and server links may both relay it).
     */
    @Volatile
    private var heldPressShownAtMs = 0L

    /**
     * The message [heldPressShownAtMs] was for: another message is never swallowed by it (also one for the same reason,
     * such as a step load's after the kiosk's own hold for a Work-In partner's weight).
     */
    @Volatile
    private var heldPressShownMessage: String? = null

    /** Marks the server link's handle events for presses the daemon held, as the local link does, per server socket. */
    private val serverHeldPresses = HeldButtonPressMatcher()

    private fun handleSafetyEvent(event: SafetyEvent) {
        // The step load holding it now (a lock-free read): one the kiosk keeps for itself says what it waits for.
        val holder = remoteStepLoad
        val heldMessage = when {
            event.reason != STEP_LOAD_PENDING -> HeldButtonPressMatcher.heldPressMessage(event.reason)
            holder?.weightUnknown == true -> AUTO_STEP_WEIGHT_NOT_LOADED_MESSAGE
            holder?.kioskWeight == true -> KIOSK_WEIGHT_PENDING_MESSAGE
            // With no reps counted, the set the step load waited for is already logged: it is still on its way out.
            setRepTracker.countedReps == 0 -> STEP_LOAD_SENDING_MESSAGE
            else -> HeldButtonPressMatcher.heldPressMessage(event.reason)
        }
        if (heldMessage != null) {
            // The daemon refused a handle / bar button engage (the attachment declared for the step shown
            // hasn't reached it yet, a weight for what is shown isn't on the motor yet, the exercise shown is done
            // off the Tonal, or a mode switch is under way): the engage was held, not cut (the daemon answers the
            // press with a weight off). Not a cutout (no banner to acknowledge, no cutout cue, the countdown keeps
            // running); just say so. A held press whose weight off the daemon couldn't confirm comes as
            // HELD_PRESS_NOT_CONFIRMED_OFF, which is no held press: a cutout.
            val now = System.currentTimeMillis()
            if (now - heldPressShownAtMs > 1_000L || heldMessage != heldPressShownMessage) {
                heldPressShownAtMs = now
                heldPressShownMessage = heldMessage
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(heldMessage))
            }
            return
        }
        // A countdown that ran out just before the cutout is never logged (re-armed for after it).
        synchronized(telemetryLock) {
            _uiStateFlow.update { it.copy(safetyEvent = event) }
            dropPendingAutoCompleteFire()
            // Auto-Adjust: the lift this cutout counts for is never adjusted, also one already noted
            cutouts.onCutout(liftSeq.get(), monotonicNowMs())
            lastAutoLift?.let { if (!it.safetyCutout && cutouts.isCutout(it.liftId)) rememberLocked(it.copy(safetyCutout = true)) }
        }
        _effectsFlow.tryEmit(KioskEffect.PlayCue(SwonalSoundEngine.Cue.SAFETY_CUTOUT))
        duckMusicForCue(1800)
    }

    // Elapsed time only. No timer sends a motor command. A cable interval waits for
    // the lifter to release and for the same fresh-off gate used for screen changes.
    private var intervalOwner: KioskUiState? = null
    private var intervalDeadline = 0L
    private var intervalPausedMs = 0L
    private var restOwner: KioskUiState? = null
    @Volatile private var frozenRest = 0
    private fun KioskUiState.sameInterval(other: KioskUiState?) = other != null &&
        isSameRoutineStepAs(other) && activeUser?.id == other.activeUser?.id &&
        sessionState.activeSessionId == other.sessionState.activeSessionId && activeExerciseId == other.activeExerciseId

    private fun KioskUiState.sameRest(other: KioskUiState?) = other != null &&
        (isSameRoutineStepAs(other) || (currentStep == null && other.currentStep == null)) &&
        activeUser?.id == other.activeUser?.id && sessionState.activeSessionId == other.sessionState.activeSessionId &&
        activeExerciseId == other.activeExerciseId

    @Synchronized
    fun toggleInterval() {
        val ui = _uiStateFlow.value
        val duration = ui.currentStep?.targetSeconds ?: return
        if (ui.authRequired || ui.authChecking || ui.safetyEvent != null || ui.restSecondsRemaining>0 ||
            ui.sessionState.activeSessionId == null || ui.currentStep?.exerciseId != ui.activeExerciseId) return
        val now = monotonicNowMs()
        if (!ui.sameInterval(intervalOwner) || intervalDeadline < 0) {
            intervalOwner = ui
            intervalPausedMs = 0
            intervalDeadline = now + duration * 1000L
        } else if (intervalDeadline > now) {
            intervalPausedMs = intervalDeadline-now
            intervalDeadline = 0
        } else if (intervalPausedMs > 0) {
            intervalDeadline = now+intervalPausedMs
            intervalPausedMs = 0
        }
    }

    @Synchronized
    fun toggleRestPause() {
        val ui = _uiStateFlow.value
        if (ui.authRequired || ui.authChecking || isWeightCurrentlyEngaged()) return
        if (frozenRest>0 && ui.sameRest(restOwner)) {
            val seconds=frozenRest
            frozenRest=0
            restOwner=null
            addRestSeconds(seconds-ui.restSecondsRemaining)
        } else if (ui.restSecondsRemaining>0) {
            skipRestTimer()
            frozenRest=ui.restSecondsRemaining
            restOwner=ui
        }
    }

    @Synchronized
    private fun tickInterval() {
        val ui = _uiStateFlow.value
        val step = ui.currentStep
        val duration = step?.targetSeconds
        val now = monotonicNowMs()
        val blocked = ui.authRequired || ui.authChecking || ui.safetyEvent!=null ||
            ui.sessionState.activeSessionId==null
        if (blocked || !ui.sameRest(restOwner) || ui.sessionState.restTimerEndsAt!=null || isWeightCurrentlyEngaged()) {
            frozenRest=0
            restOwner=null
        }
        val intervalBlocked = blocked || ui.activeExerciseId != step?.exerciseId
        if (intervalBlocked || !ui.sameInterval(intervalOwner) || duration==null) {
            intervalOwner=null
            intervalDeadline=0
            intervalPausedMs=0
        }
        val body = ui.activeExercise?.accessory=="BODYWEIGHT"
        if (!intervalBlocked && duration!=null && intervalOwner==null && !body && isWeightCurrentlyEngaged() &&
            ui.hardwareConnected && ui.restSecondsRemaining==0) {
            intervalOwner=ui
            intervalDeadline=now+duration*1000L
        }
        val remaining = when {
            intervalOwner==null || intervalDeadline<0 -> null
            intervalPausedMs>0 -> ((intervalPausedMs+999)/1000).toInt()
            else -> ((intervalDeadline-now+999)/1000).toInt().coerceAtLeast(0)
        }
        val paused = intervalPausedMs>0
        if (remaining != ui.intervalSeconds || paused!=ui.intervalPaused || (frozenRest>0)!=ui.restPaused) {
            _uiStateFlow.update { it.copy(intervalSeconds=remaining,intervalPaused=paused,restPaused=frozenRest>0) }
            if (remaining!=null && remaining in 0..3 && remaining!=ui.intervalSeconds && !paused)
                _effectsFlow.tryEmit(KioskEffect.PlayCue(if(remaining==0) SwonalSoundEngine.Cue.COUNTDOWN_FINAL else SwonalSoundEngine.Cue.COUNTDOWN_TICK))
        }
        if (remaining!=0) return
        // A stalled or disconnected timer must never log a set much later on reconnect.
        if (now-intervalDeadline>30_000L || !ui.hardwareConnected) {
            intervalDeadline=-1L
            return
        }
        if (!workoutScreenMayChange() || isWeightCurrentlyEngaged()) return
        val expiredDeadline = intervalDeadline
        val expiredOwner = intervalOwner
        intervalDeadline=-1L
        // Never infer a cable rep from time. With no count, leave the regular manual log action available.
        if (step?.targetReps!=1 || (!body && setRepCountFlow.value<=0)) return
        val tap=tapSet()
        fun sameOpenSet(): Boolean {
            val current = _uiStateFlow.value
            return current.sameInterval(ui) && current.currentStep === step && !current.authRequired &&
                !current.authChecking && current.safetyEvent == null && isTapStillOpen(tap)
        }
        fun ready(): Boolean = sameOpenSet() && !isWeightCurrentlyEngaged() && workoutScreenMayChange()
        fun retryUncommitted(): Unit = synchronized(this@SwonalRepository) {
            if (intervalDeadline == -1L && intervalOwner === expiredOwner && sameOpenSet()) {
                intervalDeadline = expiredDeadline
            }
        }
        scope.launch {
            logCompletedSetInternal(if (body) 1 else null, guard = { _, _ -> ready() },
                stillValidAtSave = ::ready, askIfNoneCounted = false,
                onBusy = ::retryUncommitted, onUncommitted = ::retryUncommitted)
        }
    }

    private fun startRestTimerLoop() {
        restTimerJob?.cancel()
        restTimerJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                tickInterval()
                val endsAt = _uiStateFlow.value.sessionState.restTimerEndsAt
                val remaining = if (frozenRest>0) frozenRest else if (endsAt != null) {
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

    /**
     * Engaged if the telemetry shown or the local daemon's last frame says so. That last frame is
     * kept when the local link drops. It counts while it is fresh, or while the local link is up
     * (a link gone quiet is reconnected by its stall watchdog), or while the server's telemetry
     * isn't live: it is skipped only once it is stale, the local link is down and the server's
     * frames are the current ones, so a dropped link's last frame can't keep every step change
     * refused or block engaging on the server. With no fresh frame from either link,
     * weightOffConfirmed still can't confirm "off", so attachment changes and engaging stay held.
     */
    /** Frames shown (any source, live or replayed) that read the weight on; see [weightOnMark]. */
    private val weightOnFramesSeen = AtomicLong(0L)

    /** Where both telemetry sources stand now, for [weightOnFrameSince]. */
    class WeightOnMark internal constructor(
        internal val local: com.swonal.kiosk.util.TelemetryFrameCounter.Snapshot,
        internal val shownOn: Long
    )

    fun weightOnMark(): WeightOnMark = WeightOnMark(localDaemon.telemetrySnapshot(), weightOnFramesSeen.get())

    /**
     * Whether any frame since [mark], from the local daemon's socket or the frames shown (server
     * or local), read the weight on, however briefly. Counted as the frames arrive, not sampled,
     * so an on-then-off pulse between two readings latches.
     */
    fun weightOnFrameSince(mark: WeightOnMark): Boolean =
        com.swonal.kiosk.util.TelemetryFrameCounter.weightOnBetween(mark.local, localDaemon.telemetrySnapshot()) ||
            weightOnFramesSeen.get() != mark.shownOn

    fun isWeightCurrentlyEngaged(): Boolean {
        if (_telemetryFlow.value.weightEnabled) return true
        if (localDaemon.lastLocalTelemetry.value?.weightEnabled != true) return false
        val now = monotonicNowMs()
        val localFresh = (now - lastLocalTelemetryAtMs) in 0L..MotorAccessoryGate.TELEMETRY_FRESH_MS ||
            localDaemon.isLastTelemetryFresh(MotorAccessoryGate.TELEMETRY_FRESH_MS)
        if (localFresh) return true
        val serverTelemetryLive = (now - lastServerTelemetryAtMs) in 0L..500L
        return localDaemon.connected.value || !serverTelemetryLive
    }

    /**
     * Whether live telemetry shows the weight off. Stricter than `!isWeightCurrentlyEngaged()`: a
     * frame must have arrived from a source that is still connected (the local daemon socket, or
     * server telemetry within [TELEMETRY_LIVE_MS]). Before any telemetry the default frame also
     * reads "off", which says nothing about the motor.
     */
    fun isWeightConfirmedOff(): Boolean {
        val localLive = localDaemon.connected.value && localDaemon.lastLocalTelemetry.value != null
        return (localLive || serverTelemetryLive()) && !isWeightCurrentlyEngaged()
    }

    /**
     * Whether a theme pack's font and corners may change the screens' layout now (`ThemeStyleGate`):
     * a new font changes text heights, which can resize the load dial and its WEIGHT OFF tap area, so
     * this is the strictest weight-off reading the kiosk has, and fails closed. All of:
     * - [weightOffConfirmed]: a fresh frame that may speak for the motor now reads off, newer than the
     *   last engage request (a Weight On tap, a Smart Handle press) and past its settle window; a
     *   local link that (re)connected and hasn't reconciled its first frame counts as no frame.
     * - [isWeightConfirmedOff] and not [isWeightCurrentlyEngaged]: live telemetry reads off.
     * - not [weightOffUnvouched]: the daemon's motor board link is up and the frame isn't a replay.
     * - not [loadBlockedNow]: no engage request is unresolved.
     * - [workoutScreenMayChange]: with a daemon on this Tonal, the fresh frame is this Tonal's own and
     *   resolves any engage request (a relayed server frame may be another Tonal's; see there). A font
     *   change can relayout the dial, so this gate is at least as strict as the workout-screen layout's.
     * - Without a daemon on this Tonal, [serverFrameConfirmsOff]: one server frame, from the daemon this
     *   kiosk's commands go to, meets all of it, and was fresh when it came in, not only when reconciled.
     * The conditions the "No reps counted" prompt needs, plus a fresh frame after any engage request.
     * Lock-free and never suspends.
     */
    fun themeStyleMayChange(nowMs: Long = monotonicNowMs()): Boolean =
        !isWeightCurrentlyEngaged() && isWeightConfirmedOff() && !weightOffUnvouched() &&
            weightOffConfirmed(nowMs) && !loadBlockedNow(nowMs) && workoutScreenMayChange(nowMs) &&
            (localDaemonExpected() || serverFrameConfirmsOff(nowMs))

    /**
     * For [themeStyleMayChange] when the kiosk reaches a motor only through the server: the last
     * reconciled server frame alone reads the weight off with the motor board link up, came in fresh and
     * resolves any engage request, and no newer frame is being taken in.
     * - By when it came in: [weightOffConfirmed] uses the reconcile stamp, so a frame held up behind the
     *   locks past [MotorAccessoryGate.TELEMETRY_FRESH_MS] reads fresh (and can resolve an engage request
     *   made while it waited) as it is published, while a newer frame, maybe reading the weight on, still
     *   waits behind it.
     * - All from one frame: the other checks read the weight, the link and the stamps one after another,
     *   so a frame published between them could pair its "off" with the arrival of the frame before it.
     *   [reconcilingServerFrame] is read after them, then the frame again: a newer one published by
     *   then, still being taken in or already done, holds the change.
     * - Not a paired kiosk's frame: the server shows those in place of its daemon's while that kiosk
     *   streams, but this kiosk's commands go to the daemon.
     */
    private fun serverFrameConfirmsOff(nowMs: Long): Boolean {
        val last = lastReconciledServerFrame ?: return false
        return _uiStateFlow.value.wsConnected && !last.fromPairedKiosk && !last.frame.linkLost &&
            MotorAccessoryGate.confirmsWeightOff(last.frame.weightEnabled, nowMs, last.arrivedAtMs, lastEngageRequestAtMs()) &&
            !reconcilingServerFrame && lastReconciledServerFrame === last
    }

    /**
     * Whether the motor software isn't answering: [start] ran more than
     * [motorUnansweredStartupGraceMs] ago (time for the daemon to come up at boot), and no telemetry
     * frame from the motor this kiosk drives came within the last [TELEMETRY_LIVE_MS] (the window
     * the kiosk gives server telemetry, and its own stall watchdog gives the local socket). Which
     * frames count:
     * - With a daemon on this Tonal ([localDaemonExpected]), only its own frames. The server relays
     *   any synced tablet's telemetry, so a relayed frame may be another Tonal's, and can't show
     *   that this one's motor answers.
     * - Otherwise (the kiosk reaches a motor only through the server) the server's live frames,
     *   once one has come this run; with none, there is no motor software to be missing.
     *
     * A daemon that died, hung, or stopped streaming while its socket stays open (its `pong`
     * replies keep the socket from looking stalled) all show up here, so the age of the last frame
     * decides, not whether a socket is open. A link that drops and is back within the window shows
     * nothing; a daemon restart (a few seconds) does show.
     *
     * While it holds, the weight shown is the last frame's and may be wrong either way (a daemon that
     * dies leaves the board holding its resistance): the kiosk says so, and a dial tap only turns the
     * weight off. Refusals that read the weight as on ([isWeightCurrentlyEngaged]) keep refusing;
     * only what they tell the lifter changes. Lock-free.
     */
    fun isMotorSoftwareUnreachable(): Boolean {
        if (localDaemon.isLastTelemetryFresh(TELEMETRY_LIVE_MS)) return false
        val nowMs = monotonicNowMs()
        if (nowMs - motorStatusSinceMs <= motorUnansweredStartupGraceMs) return false
        if (localDaemonExpected()) return true
        // A frame stamped on another thread just after nowMs was read reads as negative age: live.
        val lastFrameAtMs = lastLiveFrameAtMs
        return lastFrameAtMs > 0L && nowMs - lastFrameAtMs > TELEMETRY_LIVE_MS
    }

    /**
     * Whether the arm positions shown are live: a telemetry frame within [TELEMETRY_LIVE_MS], from this Tonal's daemon
     * when it has one ([localDaemonExpected]), else from the server. Unlike [isMotorSoftwareUnreachable] there is no
     * startup grace: no frame yet means no reading. For what the screen shows only, never for the motor.
     */
    fun armReadingsLive(): Boolean {
        if (localDaemonExpected()) return localDaemon.isLastTelemetryFresh(TELEMETRY_LIVE_MS)
        val lastFrameAtMs = lastLiveFrameAtMs
        return lastFrameAtMs > 0L && monotonicNowMs() - lastFrameAtMs <= TELEMETRY_LIVE_MS
    }

    /**
     * Whether this Tonal should have a daemon answering on the local link: it sent a frame this run
     * (its last frame is kept after the link drops), or the last boot handed it the motor
     * ([MotorBootOutcome.TAKEN_OVER]: found installed). Without either (no daemon installed, the
     * boot check couldn't run, "Take over motor on boot" off so stock Tonal drives the motor, a
     * kiosk with no Tonal) a silent local link isn't a daemon that stopped answering.
     */
    private fun localDaemonExpected(): Boolean =
        localDaemon.lastLocalTelemetry.value != null || prefs.lastBootMotorOutcome == MotorBootOutcome.TAKEN_OVER

    /** Whether any motor software should be answering: a local daemon, or a server frame came this run. */
    private fun motorSoftwareExpected(): Boolean = localDaemonExpected() || lastLiveFrameAtMs > 0L

    /**
     * No motor at all: no motor software expected ([motorSoftwareExpected]) and no motor link up or within its grace
     * ([motorLinkExpected]). A kiosk with no Tonal, or none it has heard from this run. Lock-free.
     */
    private fun noMotorExpected(): Boolean = !motorSoftwareExpected() && !motorLinkExpected()

    /** How long after [start] [isMotorSoftwareUnreachable] waits for a first frame; unit tests shorten it. */
    @Volatile
    internal var motorUnansweredStartupGraceMs = MOTOR_SOFTWARE_STARTUP_GRACE_MS

    /**
     * Whether the workout screen may change under the lifter now: re-lay out its optional cards
     * (a lifter's Workout Screen layout) or open the audio popup. Only while live telemetry confirms
     * the weight off ([isWeightConfirmedOff]: before the first frame, or with no live source, the
     * default frame's "off" says nothing about the motor), that "off" can speak for the motor
     * ([weightOffUnvouched]), it comes from a fresh frame on the current connection, and no engage
     * request is still unresolved ([loadBlockedNow]).
     *
     * The fresh frame must be this Tonal's own. With a daemon on this Tonal ([localDaemonExpected]),
     * only [localFrameFresh]: a frame received on the current, reconciled connection within
     * [MotorAccessoryGate.TELEMETRY_FRESH_MS], by the daemon client's receipt stamp. The server
     * relays any synced tablet's telemetry (as for [isMotorSoftwareUnreachable]), so with the local
     * link down a fresh server frame may be another Tonal's; and the repository's own local stamp
     * ([lastLocalTelemetryAtMs], used by [weightOffConfirmed]) is when its collector handled a
     * frame, so a collector that stalled would renew an old frame. That local frame must also
     * resolve any engage request ([localFrameResolvesEngage]): [loadBlockedNow] takes the later of
     * the local and server stamps, so a relayed server frame after the request would otherwise
     * resolve it while this Tonal's own last frame came before it. Otherwise (the kiosk reaches a
     * motor only through the server) [weightOffConfirmed]: a server frame within the window, on an
     * open server link. [isWeightConfirmedOff] alone accepts the local link's last frame as soon as
     * the link is up again, even one kept from before a disconnect, and [loadBlockedNow] only checks
     * frame times against an engage request, so with none it doesn't ask for a current frame.
     */
    fun workoutScreenMayChange(nowMs: Long = monotonicNowMs()): Boolean =
        isWeightConfirmedOff() && !weightOffUnvouched() &&
            (if (localDaemonExpected()) localFrameFresh() && localFrameResolvesEngage(nowMs) else weightOffConfirmed(nowMs)) &&
            !loadBlockedNow(nowMs)

    /**
     * For [workoutScreenMayChange] with a daemon on this Tonal: the last engage request (a Weight On
     * tap, a Smart Handle press) is resolved by the local daemon's own frames alone
     * ([MotorAccessoryGate.enableUnresolved] against the daemon client's receipt stamp, not the
     * server's), so a stalled local stream whose last frame came before the request keeps it
     * unresolved however many relayed server frames follow. Lock-free.
     */
    private fun localFrameResolvesEngage(nowMs: Long): Boolean =
        !MotorAccessoryGate.enableUnresolved(nowMs, localTelemetryReceivedAtMs(), lastEngageRequestAtMs())

    /** When the local daemon client last received a telemetry frame, on [monotonicNowMs]'s clock, or 0 for none. */
    private fun localTelemetryReceivedAtMs(): Long =
        localDaemon.lastTelemetryReceivedNanoTime()?.let(::nanoTimeToMonotonicMs) ?: 0L

    /**
     * Explicit idempotent engage/disengage:
     * - If either server or local telemetry reports engaged, or the motor software isn't answering
     *   ([isMotorSoftwareUnreachable]) -> ALWAYS disengage immediately (zero debounce), as a WEIGHT OFF press
     * - If idle -> requires unlocked auth, acknowledged safetyEvent, and 350ms enable debounce, then sends `enable_weight`
     */
    fun toggleWeight() = toggleWeight(motorUnreachable = isMotorSoftwareUnreachable())

    /**
     * [toggleWeight] with [isMotorSoftwareUnreachable] as the caller read it, so a caller that
     * already checked it ([setWeightEnabled]) acts on that one read.
     */
    private fun toggleWeight(motorUnreachable: Boolean) {
        // No live telemetry: the weight shown may be stale either way, so a tap only ever turns the
        // weight off (and says WEIGHT OFF may not have worked), never engages.
        if (isWeightCurrentlyEngaged() || motorUnreachable) {
            disableWeight(reportIfUnanswered = true)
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

        // Read before the power-action block: a startup recovery that ends in between has already set
        // the block it decided on, so one of the two reads refuses the engage.
        val pendingInstallRecoveryRunning = AppUpdateManager.pendingInstallRecoveryRunning()
        if (isEngageBlockedForPowerAction()) {
            val message = when {
                com.swonal.kiosk.util.DevicePower.lockedUntilReboot.get() -> AppUpdateManager.lockedUntilRebootMessage()
                com.swonal.kiosk.util.MotorAdmission.startupGateInstalled() -> com.swonal.kiosk.util.ENGAGE_BEFORE_RESTORE_MESSAGE
                AppUpdateManager.daemonHandoffInProgress.get() ->
                    "Finishing the update: weight stays off until the new tonal-daemon is running."
                else -> "Tonal is restarting or shutting down"
            }
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(message))
            return
        }
        // An earlier process's update is still being settled at startup: it may lock the motor until
        // reboot or hand off to a new daemon, so nothing engages until it has decided.
        if (pendingInstallRecoveryRunning) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(AppUpdateManager.PENDING_INSTALL_RECOVERY_MESSAGE))
            return
        }
        if (engageBlockedWhileAsleep) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Tonal is asleep. Tap the screen to wake it, then engage weight."))
            return
        }
        if (stockHandoffEngageBlocked.get()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Switching to Stock Tonal UI — weight engagement is temporarily blocked."))
            return
        }
        if (resumeInFlightCount.get() > 0) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Resuming workout — wait a moment before engaging weight."))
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
        // An exercise done off the Tonal: nothing to lift on the cables, so nothing is engaged. Checked again at
        // admission, where a step change to such an exercise could have landed since.
        if (offTonalShown(ui)) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(OffTonal.WEIGHT_ON_REFUSED))
            return
        }

        // A Companion's step attachment still owed, or a Companion attachment the daemon refused and the gate holds
        // again, is never handed to this engage, which would send it without require_disengaged; nor does the set
        // start on the old attachment. The tap is refused (not recorded as an engage) until a weight-off frame sends
        // the attachment flagged ([deliverOwedRemoteAttachment], the gate's flush). Checked again at admission.
        synchronized(telemetryLock) { remoteAttachmentHoldsEngageLocked() ?: motorAccessoryGate.heldForCompanion }?.let {
            showRemoteAttachmentFirst(it)
            return
        }

        // Monotonic, like the telemetry timestamps the accessory gate compares this with: a wall-clock
        // step back can't make the debounce or the gate's "frame after the engage" check stick.
        lastEnableTapMs.set(now)
        // An engage is on its way: the "No reps counted" prompt (it covers WEIGHT OFF) closes now.
        synchronized(telemetryLock) { dismissRepPromptLocked() }

        // A held attachment change goes out first, then the enable, both on ONE connection and
        // inside the gate's lock, so no automatic change can slip in between and the set never
        // starts on the attachment the motor had before. If this Kiosk's last change hasn't been
        // shown arriving yet, that connection is the one to use (the gate passes it), so the enable
        // can't overtake it. Both sends only queue on a socket, so nothing blocks under the lock.
        // Weight-off is checked again here, under the gate's lock, right before the sends: a frame
        // showing weight on may have arrived since the check above.
        var weightNowUnknown = false
        var owedRemote: String? = null
        var offTonalAtAdmission = false
        var resumeInFlightAtAdmission = false
        afterEngageAdmissionCheckForTest?.invoke()
        // telemetryLock (after frameAdmissionLock, before the gate's lock, as a frame takes them) keeps a Companion's
        // step load or a refusal from owing an attachment between this check and the sends.
        val engaged = synchronized(frameAdmissionLock) { synchronized(telemetryLock) {
            owedRemote = remoteAttachmentHoldsEngageLocked()
            offTonalAtAdmission = offTonalShown()
            resumeInFlightAtAdmission = resumeInFlightCount.get() > 0
            owedRemote == null && !offTonalAtAdmission && !resumeInFlightAtAdmission && motorAccessoryGate.engageAfterFlush { held, route ->
                // The socket is picked first and the checks apply to it: a local connection that opened
                // after the check above (onOpen doesn't take frameAdmissionLock) must have reconciled its
                // first frame, so the daemon's HANDLES restore is in [held] ahead of the enable.
                val ws = pickMotorSocket(route)
                val unreconciledLocal = ws != null && ws === localDaemon.currentSocket() && !localDaemon.isReconciled(ws)
                owedRemote = motorAccessoryGate.heldForCompanion
                if (owedRemote != null) {
                    MotorAccessoryGate.Handoff.NOT_SENT
                } else if (unreconciledLocal || !weightOffConfirmed(monotonicNowMs(), maxOf(prevTap, lastHandleEngageMs.get()))) {
                    // Against the engage before this one: this tap was just recorded as an engage request.
                    weightNowUnknown = true
                    MotorAccessoryGate.Handoff.NOT_SENT
                } else {
                    engageHandoff(held, ws)
                }
            }
        } }
        if (resumeInFlightAtAdmission) {
            lastEnableTapMs.compareAndSet(now, prevTap)
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Resuming workout — wait a moment before engaging weight."))
            return
        }
        if (offTonalAtAdmission) {
            // No engage went out: this tap no longer counts as one.
            lastEnableTapMs.compareAndSet(now, prevTap)
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(OffTonal.WEIGHT_ON_REFUSED))
            return
        }
        owedRemote?.let {
            // No engage went out: this tap no longer counts as one.
            lastEnableTapMs.compareAndSet(now, prevTap)
            showRemoteAttachmentFirst(it)
            return
        }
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

    /** Tells the lifter Weight On waits for a Companion's [accessory] to go out flagged ([toggleWeight]). */
    private fun showRemoteAttachmentFirst(accessory: String) {
        val name = accessory.lowercase(Locale.US).replace('_', ' ')
        _effectsFlow.tryEmit(KioskEffect.ShowMessage("Loading the $name for this step first. Tap Weight On again once it shows, or pick the attachment yourself."))
    }

    /**
     * Sends [held] (if any) and then `enable_weight` on [ws], the one socket [pickMotorSocket] chose
     * (the gate's route if it gave one, else the local link, else the server). Reports what went out
     * (see [MotorAccessoryGate.Handoff]). [held] goes without require_disengaged, like a lifter's
     * pick: the daemon applies it before the enable behind it (turning the weight off first if it
     * came on meanwhile), so this set starts on the attachment shown; a refusal would let that
     * enable start it on the old one. A Companion's attachment is never [held]: an engage is
     * refused while one is owed ([remoteAttachmentHoldsEngageLocked], [MotorAccessoryGate.heldForCompanion]). A weight a refusal left owed
     * for what is shown goes out between the two ([carryOwedWeight]).
     */
    private fun engageHandoff(held: String?, ws: WebSocket?): MotorAccessoryGate.Handoff {
        if (ws == null) return MotorAccessoryGate.Handoff.NOT_SENT
        if (resumeInFlightCount.get() > 0) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Resuming workout — wait a moment before engaging weight."))
            return MotorAccessoryGate.Handoff.NOT_SENT
        }
        if (experimentalSyncPending.get() && !prefs.experimentalModesEnabled) {
            _effectsFlow.tryEmit(
                KioskEffect.ShowMessage("Confirming experimental modes off with motor daemon — try again in a moment.")
            )
            scope.launch { syncExperimentalModesToDaemon(reportFailure = true) }
            return MotorAccessoryGate.Handoff.NOT_SENT
        }
        val viaLocal = ws === localDaemon.currentSocket()
        if (held != null) {
            if (!sendAccessoryOn(ws, viaLocal, held, requireDisengaged = false)) return MotorAccessoryGate.Handoff.NOT_SENT
            noteAttachmentCarried(held)
        }
        carryOwedWeight(ws, viaLocal)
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

    /** [requireDisengaged]: the daemon refuses it while the weight is engaged ([REQUIRE_DISENGAGED]). */
    private fun sendAccessoryOn(ws: WebSocket, viaLocal: Boolean, accessory: String, requireDisengaged: Boolean): Boolean =
        if (viaLocal) {
            localDaemon.setAccessoryOn(ws, accessory, requireDisengaged)
        } else {
            ws.send(
                SwonalJson.encodeToString(
                    buildJsonObject {
                        put("type", "set_accessory")
                        put("accessory", accessory)
                        if (requireDisengaged) put(REQUIRE_DISENGAGED, true)
                    }
                )
            )
        }

    /** Like [sendAccessoryOn], for `set_weight` with [command]. */
    private fun sendWeightOn(ws: WebSocket, viaLocal: Boolean, command: WeightCommand, requireDisengaged: Boolean): Boolean =
        if (viaLocal) {
            localDaemon.setWeightOn(ws, command.weightLb, command.mode, command.modifierPct, requireDisengaged)
        } else {
            ws.send(
                SwonalJson.encodeToString(
                    buildJsonObject {
                        put("type", "set_weight")
                        put("weight_lb", command.weightLb)
                        put("profile", command.mode)
                        put("modifier_pct", command.modifierPct)
                        if (requireDisengaged) put(REQUIRE_DISENGAGED, true)
                    }
                )
            )
        }

    /**
     * Always allowed (even while locked or backgrounded): disengages via local fail-safe + server WS in parallel.
     *
     * [reportIfUnanswered]: the lifter pressed a WEIGHT OFF control. The command goes out exactly as
     * without it, and then the kiosk says it may not have worked ([WEIGHT_OFF_UNANSWERED]) when the
     * motor software isn't answering ([isMotorSoftwareUnreachable], told at once), or when the local
     * daemon didn't acknowledge the HTTP disengage (a send queued on its socket doesn't count) and no
     * live server telemetry shows another route to it (told once that is known; [WEIGHT_OFF_NO_MOTOR_LINK] instead when no motor
     * software was expected, e.g. stock Tonal drives the motor). Internal disengages (a step change,
     * the screen going to sleep, the kiosk leaving the foreground) leave it off: they say what they
     * did themselves.
     */
    fun disableWeight(reportIfUnanswered: Boolean = false) {
        // Queue it on the local socket now, so a command sent right after (e.g. a web client's
        // disable_weight then set_accessory) reaches the daemon after the disable, not before.
        localDaemon.disableWeightDirect()
        val toldUnanswered = reportIfUnanswered && isMotorSoftwareUnreachable()
        if (toldUnanswered) _effectsFlow.tryEmit(KioskEffect.ShowMessage(WEIGHT_OFF_UNANSWERED))
        scope.launch(Dispatchers.IO) {
            val localTookIt = localDaemon.emergencyDisableWeight()
            if (reportIfUnanswered && !toldUnanswered && !localTookIt && !serverTelemetryLive()) {
                val msg = if (motorSoftwareExpected()) WEIGHT_OFF_UNANSWERED else WEIGHT_OFF_NO_MOTOR_LINK
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
            }
        }
        sendWs(buildJsonObject { put("type", "disable_weight") })
    }

    /** A live server frame within [TELEMETRY_LIVE_MS], with the server socket open and its daemon connected. */
    private fun serverTelemetryLive(): Boolean {
        val ui = _uiStateFlow.value
        // Same clock as the stamp (monotonicNowMs); 0 means no live server frame since the last daemon_status.
        val serverAtMs = lastServerTelemetryAtMs
        return ui.wsConnected && ui.daemonConnected && serverAtMs > 0L &&
            (monotonicNowMs() - serverAtMs) in 0L until TELEMETRY_LIVE_MS
    }

    /**
     * A Smart Handle `toggle_weight` press arrived: the daemon has acted on it already, but a frame
     * showing the result may not have. With the weight reading off it was an engage, so it is an
     * engage request until telemetry resolves it ([lastEngageRequestAtMs]), and an open "No reps
     * counted" prompt (it covers WEIGHT OFF) closes now, not only once a frame shows the weight on.
     * Called with no lock held.
     */
    private fun noteHandleToggle() {
        if (isWeightCurrentlyEngaged()) return
        lastHandleEngageMs.set(monotonicNowMs())
        synchronized(telemetryLock) { dismissRepPromptLocked() }
    }

    fun setWeightEnabled(enabled: Boolean) {
        if (!enabled) {
            disableWeight()
            return
        }
        // A client's engage request while the motor software isn't answering: refused, and nothing is
        // sent. Not turned into WEIGHT OFF (as a dial tap is): it asked for weight, and someone may be
        // lifting the load it would drop.
        if (isMotorSoftwareUnreachable()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(ENGAGE_REFUSED_MOTOR_UNANSWERED))
            return
        }
        if (!isUiAliveForWatchdog()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Cannot engage motor while Kiosk UI is inactive or locked"))
            return
        }
        if (!isWeightCurrentlyEngaged()) {
            afterEngageUnreachableCheckForTest?.invoke()
            // Not read again: an explicit engage is refused above or goes through the usual engage
            // checks, never turned into a WEIGHT OFF press. Telemetry that went stale since still
            // stops it there (the weight is kept off until a fresh frame).
            toggleWeight(motorUnreachable = false)
        }
    }

    /** Unit tests only: runs in [setWeightEnabled] between its motor-software check and the engage. */
    @Volatile
    internal var afterEngageUnreachableCheckForTest: (() -> Unit)? = null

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

    private val stockHandoffEngageBlocked = AtomicBoolean(false)

    fun setEngageBlockedForStockHandoff(blocked: Boolean) {
        stockHandoffEngageBlocked.set(blocked)
    }

    fun setEngageBlockedWhileAsleep(blocked: Boolean) {
        engageBlockedWhileAsleep = blocked
    }

    fun isEngageBlockedForPowerAction(): Boolean {
        // Startup: a Restart / Shut Down from an earlier kiosk process may be pending until the
        // restore's result is applied (MotorAdmission's startup gate).
        if (com.swonal.kiosk.util.MotorAdmission.startupGateInstalled()) return true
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
    suspend fun disableWeightAndConfirmOff(timeoutMs: Long = 3_000L): WeightOffConfirmation.Result =
        disableWeightAndConfirmOffMarked(timeoutMs).result

    /**
     * [disableWeightAndConfirmOff], with the [WeightOnMark] at the reading that decided it: for
     * [WeightOffConfirmation.Result.CONFIRMED_OFF], the frames counted up to the confirming
     * snapshot, so [weightOnFrameSince] catches a weight-on frame after that reading even if the
     * weight reads off again before the caller looks (a Restart / Shut Down's veto starts here).
     */
    suspend fun disableWeightAndConfirmOffMarked(
        timeoutMs: Long = 3_000L
    ): com.swonal.kiosk.util.PowerActionLockPolicy.OffConfirmation<WeightOnMark> {
        // Best effort only: the server may not be connected to this Tonal's daemon.
        sendWs(buildJsonObject { put("type", "disable_weight") })
        val localSent = localDaemon.disableWeightAcknowledged()
        // Baseline once the daemon has acknowledged applying the disable: only frames after it count.
        val localBefore = localDaemon.telemetrySnapshot().frames
        if (!localSent) {
            val result = if (isWeightCurrentlyEngaged()) {
                WeightOffConfirmation.Result.STILL_ENGAGED
            } else {
                WeightOffConfirmation.Result.NO_RESPONSE
            }
            return com.swonal.kiosk.util.PowerActionLockPolicy.OffConfirmation(result, weightOnMark())
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            // The shown-frame count first: a frame shown between the two reads then counts as after
            // the mark (the safe side).
            val shownBefore = weightOnFramesSeen.get()
            val now = localDaemon.telemetrySnapshot()
            val result = WeightOffConfirmation.evaluate(
                newLocalFrames = now.frames - localBefore,
                consecutiveLocalOffFrames = now.offRun,
                engagedNow = isWeightCurrentlyEngaged(),
                timedOut = SystemClock.elapsedRealtime() >= deadline
            )
            if (result != null) {
                return com.swonal.kiosk.util.PowerActionLockPolicy.OffConfirmation(result, WeightOnMark(now, shownBefore))
            }
            delay(50L)
        }
    }

    suspend fun disableWeightAndAwait(): Boolean {
        val localBefore = localDaemon.telemetrySnapshot().frames
        sendWs(buildJsonObject { put("type", "disable_weight") })
        val localOk = localDaemon.emergencyDisableWeight()
        // Wait briefly for telemetry to confirm weight is off; never treat an acknowledged write
        // as success while telemetry still shows engaged, and never treat absent/stale telemetry
        // as confirmation when the disengage request itself failed.
        repeat(6) {
            val now = localDaemon.telemetrySnapshot()
            val freshOff = now.frames > localBefore && now.offRun > 0
            if (!isWeightCurrentlyEngaged() && (localOk || freshOff)) return true
            delay(50L)
        }
        val now = localDaemon.telemetrySnapshot()
        val freshOff = now.frames > localBefore && now.offRun > 0
        return localOk || (!isWeightCurrentlyEngaged() && freshOff)
    }

    /**
     * When a motor link was last seen up (or seen to drop) or last carried a motor command
     * (monotonic, so a wall-clock step can't stretch or cut the grace); 0 until then. See
     * [motorLinkExpected].
     */
    @Volatile
    private var motorLinkSeenAtMs = 0L

    private fun carried(sent: Boolean): MotorSend {
        if (!sent) return MotorSend.NO_LINK
        motorLinkSeenAtMs = monotonicNowMs()
        return MotorSend.SENT
    }

    /** Unit tests only: a motor link was seen now, as a command a link carried stamps it ([carried]). */
    internal fun noteMotorLinkSeenForTest() {
        motorLinkSeenAtMs = monotonicNowMs()
    }

    /**
     * Whether there is a motor to keep in step with the screen, so a step change whose attachment
     * or weight no link carried must be held: the hardware reads connected, or a link to it was up
     * within the last [MOTOR_LINK_GRACE_MS]. That covers a link that dropped mid-change, before
     * (or just after) [KioskUiState.hardwareConnected] caught up. With no motor at all (no daemon,
     * or none seen for longer than that) the step changes as it always has, so routines still run
     * without a Tonal and a long outage doesn't leave the kiosk stuck on a step; the attachment of
     * the step shown is resent once a link is back and the weight reads off ([pendingAttachmentResend]).
     * Once a motor has been seen this run, though, a change to another attachment is held whatever
     * this says ([attachmentChangeUntold]).
     */
    private fun motorLinkExpected(): Boolean {
        if (_uiStateFlow.value.hardwareConnected || localDaemon.connected.value) return true
        val seenAt = motorLinkSeenAtMs
        // Monotonic, as the stamp: a wall-clock step must not keep a motor expected, or end its grace early.
        return seenAt > 0L && monotonicNowMs() - seenAt <= motorLinkGraceMs
    }

    /**
     * After the motor link drops: no live frame may come to show another client's held exercise
     * ([applyHeldServerExercise]), so once the no-motor grace has passed with no link back
     * ([motorLinkExpected]) it is shown (or released) here instead of staying held forever, even
     * when the last frame read the weight on: [serverExerciseHeldNow] holds nothing then. If the
     * grace was renewed meanwhile (a command a link carried), it checks again once that grace ends.
     * It stops once nothing is held, or a link is back (its frames apply it then).
     */
    private fun releaseHeldServerExerciseAfterGrace() {
        scope.launch {
            var wait = motorLinkGraceMs + 100L
            while (true) {
                delay(wait)
                // Lock-free reads and applyHeldServerExercise only, under telemetryLock; the delay is outside it.
                wait = synchronized(telemetryLock) {
                    when {
                        heldServerExercise == null -> null
                        _uiStateFlow.value.hardwareConnected || localDaemon.connected.value -> null
                        !motorLinkExpected() -> { applyHeldServerExercise(); null }
                        else -> (motorLinkSeenAtMs + motorLinkGraceMs - monotonicNowMs()).coerceAtLeast(0L) + 100L
                    }
                } ?: return@launch
            }
        }
    }

    /** [MOTOR_LINK_GRACE_MS]; unit tests shorten it rather than wait out the real one. */
    @Volatile
    internal var motorLinkGraceMs = MOTOR_LINK_GRACE_MS

    /** Unit tests only: the attachment still owed to the motor ([pendingAttachmentResend]), if any. */
    internal fun pendingAttachmentResendForTest(): String? = synchronized(telemetryLock) { pendingAttachmentResend?.accessory }

    /** Unit tests only: the change the accessory gate holds for the next idle frame or engage, if any. */
    internal fun heldAttachmentForTest(): String? = motorAccessoryGate.pending

    /** [MotorSend.NO_LINK] counts as sent when there is no motor to keep in step ([motorLinkExpected]). */
    private fun sentUnlessMotorExpected(result: MotorSend): MotorSend =
        if (result == MotorSend.NO_LINK && !motorLinkExpected()) MotorSend.SENT else result

    /**
     * The attachment a link last carried to the motor (any set_accessory: a step change's, a pick,
     * one the accessory gate sent, see [noteAttachmentCarried]); null until one has this run.
     */
    @Volatile
    private var lastCarriedAccessory: String? = null

    /**
     * Under [telemetryLock]: whether a step, exercise or workout change to [accessory] that no link
     * carried must be held even with no motor expected any more ([motorLinkExpected]): a motor has
     * been seen this run, and [accessory] isn't the attachment a link last carried to it (the one
     * shown, if none has been). The daemon keeps its last declaration while the kiosk's socket is
     * down (and across its own restart), so after a long outage it may still expect, and have, the
     * old attachment: a Smart Handle press before the new declaration reaches it would engage on
     * that one under a step that shows another (with the bar's tilt cutout off, say). Sending the
     * declaration first on the next socket can't stop a press made before it. A change that keeps
     * the attachment keeps the grace; with no motor ever seen (standalone, no Tonal) nothing changes.
     */
    private fun attachmentChangeUntold(accessory: String): Boolean {
        if (motorLinkSeenAtMs == 0L) return false
        val told = lastCarriedAccessory ?: _uiStateFlow.value.activeExercise?.let { attachmentOwedFor(it) }
        return !accessory.equals(told, ignoreCase = true)
    }

    /**
     * What a step, exercise or workout change that reached no link tells the lifter. With no motor
     * expected any more ([motorLinkExpected]) such a change was held only for its attachment
     * ([attachmentChangeUntold]), and stays held until a link is back, however often it is retried.
     */
    private fun motorUnreachableMessage(): String =
        if (motorLinkExpected()) MOTOR_UNREACHABLE_NOT_CHANGED else ATTACHMENT_CHANGE_NEEDS_MOTOR

    /**
     * What a step, exercise or workout change the kiosk didn't make tells the lifter: that the motor
     * can't be reached when no link carried its send ([sendResult] [MotorSend.NO_LINK]:
     * [motorUnreachableMessage]) or the motor software isn't answering ([isMotorSoftwareUnreachable]:
     * the "on" it was refused for is the last frame, and turning the weight off can't be confirmed:
     * [MOTOR_UNREACHABLE_NOT_CHANGED]), else to turn the weight off first ([WEIGHT_ON_NOT_CHANGED]).
     * [sendResult] null: refused before anything was sent.
     */
    private fun changeRefusedMessage(sendResult: MotorSend?): String = when {
        sendResult == MotorSend.NO_LINK -> motorUnreachableMessage()
        // Not ATTACHMENT_CHANGE_NEEDS_MOTOR: no attachment change need be involved here.
        isMotorSoftwareUnreachable() -> MOTOR_UNREACHABLE_NOT_CHANGED
        else -> WEIGHT_ON_NOT_CHANGED
    }

    /**
     * The `set_weight` [setWeight] sends: weight, profile and the modifier sent (the profile's effective one, trimmed
     * so the peak stays within the range's top: [Units.capModifierPct]). [askedModifierPct]: the effective modifier
     * before that trim (what the lifter, step or preference asked for), for the notice; not part of the load.
     */
    private class WeightCommand(
        val weightLb: Double,
        val mode: String,
        val modifierPct: Int,
        val askedModifierPct: Int = modifierPct,
        val askedWeightLb: Double = weightLb,
        /** The range top it was sized under (the lowest, if sized again): what explains a lowering, for the notice. */
        val sizedUnderMaxLb: Double = Double.POSITIVE_INFINITY,
        /**
         * Whether the move it loads is a Smart Bar move, for the notice's numbers (bar totals); null: the move shown
         * when the notice is said. Set for the load of a step or exercise change ([noticeBarMove]), sent before the
         * new move is shown, and kept while it is owed.
         */
        val barMove: Boolean? = null
    ) {
        fun isSameLoadAs(other: WeightCommand): Boolean = isLoad(other.weightLb, other.mode, other.modifierPct)

        /** Whether [frame]'s target, profile and modifier are this load. */
        fun isShownBy(frame: TelemetryFrame): Boolean = isLoad(frame.targetWeightLb, frame.profileMode, frame.modifierPct)

        private fun isLoad(lb: Double, profile: String, pct: Int): Boolean =
            lb == weightLb && profile.equals(mode, ignoreCase = true) && pct == modifierPct
    }

    /**
     * Bumped, under [weightSendLock], by every weight a socket took ([noteWeightSent]: [setWeight],
     * the lifter's own included, and [carryOwedWeight]) or that is owed until the board link is
     * back ([oweWeightUntilLinkBack]), by a change shown without a weight of its own or sent but not
     * shown ([settleChangeWeight]), by Finish (the kiosk's own or another client's), by another
     * client's workout start or session for another lifter ([createSessionUnlessLoaded]'s gated
     * case), and by a Work-In partner's weight the motor already has
     * ([applyWorkInWeight]): a refusal of a weight that isn't the newest any more leaves nothing
     * owed, and a weight owed for what was shown before no longer goes out. A
     * weight that went nowhere (no link took it, or a change held while the board link is down)
     * moves nothing, so what it would have replaced is still owed.
     */
    private val weightIntentSeq = AtomicLong(0L)

    /**
     * A weight sent for one lifter alone (a Work-In partner's weight, [applyWorkInWeight]; one
     * through [sendLifterWeight], such as a switch's remembered weight; a Companion's step load; a held AUTO
     * step's load; or a coach load, unless it was another lifter's suggestion a server showed,
     * [executeCoachAction]) while it is the newest weight
     * ([weightIntentSeq] = [lifterWeightSeq]), sent or owed, and the lifter it is for. Another
     * lifter picked meanwhile makes it stale ([endLifterWeightIntent]): it is never put on them,
     * neither when a refusal comes back nor when it would be delivered. Guarded by [weightSendLock].
     */
    private var lifterWeightSeq = 0L
    private var lifterWeightUserId: String? = null
    private var lifterWeightPairRevision: Long? = null
    // Follows the weight sequence through refusals and engage handoffs even if the step waiter changes.
    private var lifterWeightSessionId: String? = null

    // A detached hold may observe the original send, but neither a retry nor a late refusal
    // may send it into the new session, even if another attachment inherits the hold.
    private var detachedWeightSeq: Long? = null

    private fun staleSessionWeightLocked(seq: Long): Boolean =
        seq == detachedWeightSeq || (seq == lifterWeightSeq && lifterWeightSessionId != null &&
            lifterWeightSessionId != localEngine.getSessionState().activeSessionId)

    /** [userId] is the lifter now: a weight sent for someone else alone (a Work-In partner's, a coach load scoped to them) no longer goes out ([lifterWeightSeq]). */
    private fun endLifterWeightIntent(userId: String) {
        synchronized(weightSendLock) {
            val forUser = lifterWeightUserId ?: return
            when {
                // Another weight came after it: nothing of theirs is left to end.
                lifterWeightSeq != weightIntentSeq.get() -> lifterWeightUserId = null
                forUser != userId -> {
                    weightIntentSeq.incrementAndGet()
                    lifterWeightUserId = null
                }
            }
        }
    }

    /**
     * Under [weightSendLock], as [owed] is about to go out: drops it if it is a weight sent for one
     * lifter alone ([lifterWeightSeq]: a Work-In partner's, a coach load scoped to them) for a lifter who is no longer the active one (a rotation the
     * engine made itself, such as a local Work-In log's, ends no intent: [endLifterWeightIntent]
     * runs only on [switchUser]), so it never goes out for the next lifter. True if dropped.
     */
    private fun dropOwedWeightForAnotherLifterLocked(owed: OwedWeight): Boolean {
        if (owed.seq != lifterWeightSeq) return false
        val forUser = lifterWeightUserId ?: return false
        if (forUser == activeLifterKey() && !staleSessionWeightLocked(owed.seq) &&
            (lifterWeightPairRevision == null || lifterWeightPairRevision == localEngine.workInRevision())
        ) return false
        owedWeight = null
        // An AUTO step's hold that took that weight over waits for it no more, but stays at the new intent: the AUTO
        // step's own weight is still unknown ([followRemoteStepLoad]).
        val dropped = owed.seq
        partnerWeightDiscarded = dropped to weightIntentSeq.incrementAndGet()
        lifterWeightUserId = null
        return true
    }

    /**
     * The intent of the last weight sent for one lifter alone that was dropped while owed
     * ([dropOwedWeightForAnotherLifterLocked]), and the intent the drop moved on to: an AUTO step's hold
     * ([RemoteStepLoad.weightUnknown]) at the first follows it to the second ([followRemoteStepLoad]). Guarded by
     * [weightSendLock].
     */
    private var partnerWeightDiscarded: Pair<Long, Long>? = null

    /**
     * After a Work-In rotation to [userId] (switch [seq] committed): the partner's weight ([load],
     * null if it no longer applies), sent if the weight reads off, else owed until it does
     * ([deliverOwedWeight]), as a refused weight is; for [userId] only ([lifterWeightSeq]). If the
     * latest frame already shows it, nothing is sent, but a weight owed before it is dropped. Owed
     * and the lifter told while the daemon reports its board link down, as with the kiosk's own
     * rotation ([oweWeightUntilLinkBack]); owed quietly under load. Sent or owed, Smart Handle / Bar button engages
     * are held until the motor has it ([holdButtonForKioskWeightLocked]): until then it may still have the previous
     * lifter's load. Nothing if a newer switch was asked for since, or the kiosk is locked.
     */
    private fun applyWorkInWeight(seq: Long, userId: String, load: () -> WeightCommand?) {
        var message: String? = null
        synchronized(telemetryLock) {
            // The intent of the weight sent or owed, which the button is held for.
            var heldSeq: Long? = null
            synchronized(weightSendLock) {
                if (switchUserSeq.get() != seq || _uiStateFlow.value.authRequired) return
                if (localEngine.getSessionState().activeUserId != userId) return
                val revision = localEngine.workInRevision() ?: return
                val c = load() ?: return
                if (motorHasLoad(c)) {
                    // Already the motor's load: nothing to send, but it is the newest weight, so one
                    // owed for the previous lifter no longer goes out for this one.
                    noteDialShows(c)
                    noteLoweredLoad(c, _uiStateFlow.value.weightLimits, handChange = false)
                    owedWeight = null
                    weightIntentSeq.incrementAndGet()
                } else {
                    val result = if (isWeightCurrentlyEngaged()) MotorSend.REFUSED
                    else setWeight(
                        c.weightLb, c.mode, c.modifierPct, allowWhileEngaged = false, owedIfLinkLost = false,
                        askedModifierPct = c.askedModifierPct, askedWeightLb = c.askedWeightLb,
                        sizedUnderMaxLb = c.sizedUnderMaxLb
                    )
                    if (result != MotorSend.SENT) owedWeight = OwedWeight(weightIntentSeq.incrementAndGet(), c)
                    // Sent, setWeight's send took the intent: either way it is the newest now.
                    heldSeq = weightIntentSeq.get()
                    if (result == MotorSend.NO_LINK && motorBoardLinkLost()) {
                        message = loadRefusedMessage(LOAD_REFUSED_LINK_LOST, monotonicNowMs())
                    }
                }
                recordLifterWeightLocked(weightIntentSeq.get(), userId, revision)
            }
            heldSeq?.let { holdButtonForKioskWeightLocked(userId, it) }
        }
        message?.let { _effectsFlow.tryEmit(KioskEffect.ShowMessage(it)) }
    }

    /**
     * Under [telemetryLock], not [weightSendLock], as the kiosk sends or owes a weight of its own for [userId] at
     * intent [seq]: a Work-In partner's ([applyWorkInWeight]; [oweShownPartnerLoadLocked]), any weight scoped to the
     * lifter shown ([sendLifterWeight]: a Work-In log's, a lifter switch's remembered or suggested weight), a coach
     * load ([executeCoachAction]), or a load the daemon refused that the kiosk owes
     * ([holdButtonForRefusedWeightLocked]): until the motor has it (owed, it goes out on a weight-off frame,
     * [deliverOwedWeight], or ahead of the kiosk's own Weight On, [carryOwedWeight]; sent, it may still be on its way,
     * through server-app say, or be refused) the motor may keep the previous load, so a Smart Handle / Bar press would
     * start [userId]'s set at it. Button engages are held as for a Companion's step load, through a silent one that
     * only waits for that weight ([RemoteStepLoad.kioskWeight]), with the same release
     * ([updateButtonEngageHoldLocked]): it follows the weight as it goes out ([followRemoteStepLoad]), holds again if
     * the daemon refuses it (owed again at its intent), and releases once a frame after the daemon acknowledged its
     * send on the direct socket open now shows it, or, on the next frame's settle, once it is no longer the newest
     * weight asked for (a newer weight, Finish, the owed weight dropped), or as [userId] stops lifting. It takes the
     * place of any step load before it, superseded ([supersedeRemoteStepLoadLocked]), as the newer weight would
     * supersede it on the next frame. Nothing new if [seq] is no longer the newest intent, or is neither owed nor the
     * last send (a frame already showed that send go in, [retireShownWeightSend]: the motor has it); the step load
     * before it is still superseded then, and the hold is released.
     */
    private fun holdButtonForKioskWeightLocked(userId: String, seq: Long) {
        supersedeRemoteStepLoadLocked()
        // The weight it waits for, and whether it is owed: as owed, or as it went out (its mode and range as sent).
        val held = synchronized(weightSendLock) {
            if (weightIntentSeq.get() != seq) {
                null
            } else {
                owedWeight?.takeIf { it.seq == seq }?.let { it.command to true }
                    ?: lastWeightSend?.takeIf { it.seq == seq }?.let { it.command to false }
            }
        }
        if (held != null) {
            val (command, owed) = held
            remoteStepLoad = RemoteStepLoad(id = "", reply = {}, userId = userId, kioskWeight = true).also {
                it.seq = seq
                it.weight = command
                it.owing = owed
                // Sent: it went out just now (a resend waits HELD_WEIGHT_LAND_MS from here).
                if (!owed) it.weightOutAtMs = monotonicNowMs()
                it.holdsButton = true
                // The daemon is asked to acknowledge that send now, while it is still the last on the direct socket.
                if (!owed) ackHeldStepWeightLocked(it)
            }
        }
        updateButtonEngageHoldLocked()
    }

    /**
     * Under [telemetryLock], not [weightSendLock], once the daemon refused a load the kiosk sent by itself and the
     * kiosk owes it ([oweRefusedWeight]): the motor kept the load it had, so button engages are held until the owed
     * weight is back on the motor, with the same release as every hold ([updateButtonEngageHoldLocked]). A step load
     * at that weight's intent once it follows the weight's last delivery ([followRemoteStepLoad]: a Weight On may have
     * carried it, [carryOwedWeight]) (a Companion's, or the kiosk's own silent one) holds for it from here, whether
     * or not reps are counted, and one with no weight of its own waits for it; otherwise the kiosk holds for it itself
     * ([holdButtonForKioskWeightLocked]).
     */
    private fun holdButtonForRefusedWeightLocked() {
        val step = remoteStepLoad
        // Its intent as it is now: a Weight On that carried its owed weight ([carryOwedWeight]) moved it on, and the
        // refusal of that send can come before any frame settles it.
        step?.let { followRemoteStepLoad(it) }
        val owed = synchronized(weightSendLock) { owedWeight } ?: return
        if (step != null && step.seq == owed.seq) {
            step.holdsButton = true
            // One with no weight of its own (an attachment alone) waits for this one too, as for one it carried on.
            if (step.weight == null) {
                step.weight = owed.command
                step.owing = true
                step.weightShown = false
            }
            updateButtonEngageHoldLocked()
        } else {
            holdButtonForKioskWeightLocked(activeLifterKey(), owed.seq)
        }
    }

    /**
     * Under [telemetryLock], as switch [switchSeq] publishes a Work-In rotation's lifter: their weight is decided and
     * sent only after the switch's commit and save ([applyWorkInWeight]), and until then the motor has the previous
     * lifter's load. Button engages are held from here by a silent step load that waits for that decision
     * ([RemoteStepLoad.switchSeq]: owed while it is the newest weight intent), unless a step load for the lifter shown
     * is already in place (it holds, or not, on its own terms). [applyWorkInWeight]'s own hold replaces it,
     * and so does a Companion's step load for the lifter that comes in first; [releaseSwitchWeightHold] lets it
     * go once that has run, whatever it did, and as the switch's coroutine ends. A newer weight intent or a lifter
     * switch ends it too, as for every hold.
     */
    private fun holdButtonUntilSwitchWeightLocked(switchSeq: Long) {
        if (remoteStepLoad != null) return
        remoteStepLoad = RemoteStepLoad(
            id = "", reply = {}, userId = activeLifterKey(), kioskWeight = true, switchSeq = switchSeq
        ).also {
            it.seq = synchronized(weightSendLock) { weightIntentSeq.get() }
            it.owing = true
            it.holdsButton = true
        }
        updateButtonEngageHoldLocked()
    }

    /**
     * Lets go of switch [switchSeq]'s own hold ([holdButtonUntilSwitchWeightLocked]), if it is still in place. One that
     * took over a refused weight meanwhile ([holdButtonForRefusedWeightLocked]) keeps holding for that weight, as a
     * plain hold ([holdButtonForKioskWeightLocked]), until the motor has it.
     */
    private fun releaseSwitchWeightHold(switchSeq: Long) = synchronized(telemetryLock) {
        val hold = remoteStepLoad
        if (hold?.switchSeq != switchSeq) return@synchronized
        // At its weight's intent as it is now (a Weight On may have carried that weight since the last frame).
        followRemoteStepLoad(hold)
        if (!hold.kioskWeight) {
            // A Companion attachment-only request carried the pending switch decision: keep its attachment status
            // and reply, and settle the switch hold off now that the switch has decided.
            hold.switchSeq = null
            settleRemoteStepLoad(_telemetryFlow.value, live = false)
        } else if (hold.weight != null) {
            holdButtonForKioskWeightLocked(hold.userId, hold.seq)
        } else {
            remoteStepLoad = null
            updateButtonEngageHoldLocked()
        }
    }

    /**
     * A Companion's step load ([applyRemoteStepLoad]): who asked ([id], answered through [reply]), the
     * lifter it is for, the [weightIntentSeq] it is the newest weight intent at ([seq]: its weight, sent
     * or owed as [owedWeight], or the seq it came in at if it has none), and the attachment it still
     * owes ([accessory]). Guarded by [telemetryLock]; [seq] is moved under [weightSendLock] too, and
     * [carryOwedWeight] (no [telemetryLock] there) only reads it, hence the volatile fields.
     */
    /** The kiosk's lifter now, empty if it has none: whose a Companion's step load is ([RemoteStepLoad.userId]). */
    private fun activeLifterKey(): String = localEngine.getSessionState().activeUserId.takeIf { it.isNotBlank() }.orEmpty()

    /**
     * [userId] is the lifter it was taken for, empty if the kiosk had none: it is theirs alone ([activeLifterKey]).
     * [kioskWeight] and [weightUnknown] mark a silent one the kiosk keeps for itself, with no Companion to answer,
     * only to hold button engages ([updateButtonEngageHoldLocked]): [kioskWeight], for a weight of its own the kiosk
     * sent or owes at its [seq] ([holdButtonForKioskWeightLocked]), or, with [switchSeq], for a Work-In rotation's
     * weight not decided yet as that switch publishes its lifter ([holdButtonUntilSwitchWeightLocked]: owed while it is
     * the newest weight intent); [weightUnknown], for an AUTO step a Companion shows whose weight the kiosk couldn't
     * work out, owed until a newer weight intent ([refuseRemoteStepLoad]).
     */
    private class RemoteStepLoad(
        val id: String,
        val reply: (StepLoadStatus) -> Unit,
        val userId: String,
        val kioskWeight: Boolean = false,
        val weightUnknown: Boolean = false,
        @Volatile var switchSeq: Long? = null,
        val sessionId: String? = null,
        val requireNoSession: Boolean = false
    ) {
        @Volatile var seq = 0L
        @Volatile var accessory: String? = null
        /**
         * Whether it asked for a weight. Only then is a weight owed at its [seq] its own: an attachment-only step
         * load takes the seq it came in at, where a weight the kiosk owes (its own, a Work-In partner's) may sit,
         * and must neither report that weight as its own nor drop it when superseded.
         */
        @Volatile var hasWeight = false
        var reducedSet: ReducedProgramSet? = null
        /**
         * The attachment it sent ([sendCompanionPickLocked]) or handed to an engage, until a frame shows the motor
         * on it: while the kiosk owes or holds that attachment again, so does this step load ([stepAttachmentReowed]).
         */
        var sentAccessory: String? = null
        /**
         * What was declared (expect_accessory) before its owed [accessory] was: put back if that attachment is
         * dropped without going out, so the daemon doesn't hold button engages for an attachment nothing will send.
         * Null once the kiosk declares that same attachment for itself ([declareAccessory]): the declaration is then
         * the kiosk's own, for what it shows, and stays.
         */
        var declarationBefore: PriorDeclaration? = null
        /**
         * The kiosk's own owed attachment resend ([pendingAttachmentResend]) its owed [accessory] replaced (it is
         * newer): put back if that attachment is dropped without going out.
         */
        var resendBefore: PendingAttachment? = null
        /** Whether it owed something when last settled: only then is a drop or a supersede worth telling. */
        var owing = false
        /**
         * Whether it holds button engages ([updateButtonEngageHoldLocked]): a Companion's once it owed something while
         * reps were counted (or the daemon refused its weight); the kiosk's own silent ones ([kioskWeight],
         * [weightUnknown]) from the start.
         */
        var holdsButton = false
        /**
         * The weight a hold it keeps waits for on the motor ([weightShown]): the one it asked for
         * ([weightCommandFor], set as it comes in, whether sent, owed or already on the motor); for one with none,
         * that of the held step load it superseded with that weight still on its way ([applyRemoteStepLoad]); for the
         * kiosk's own [kioskWeight] one, the weight it sent or owes; else null. Replaced by what
         * went out when an owed one is delivered ([followRemoteStepLoad]: in standard if experimental modes were
         * turned off meanwhile) or sent again ([resendHeldStepWeightLocked]).
         */
        var weight: WeightCommand? = null
        /**
         * When its [weight] last went out ([monotonicNowMs]): as it last stopped owing anything (then, or earlier),
         * or its last resend ([resendHeldStepWeightLocked]). Null while owing.
         */
        var weightOutAtMs: Long? = null
        /**
         * Whether the motor has had its [weight] since it last owed anything, as [heldStepWeightShown] tells. Until
         * then a hold it keeps stays ([updateButtonEngageHoldLocked]).
         */
        var weightShown = false
        /**
         * Its own acknowledgement of the send of its [weight] with intent [weightAckSeq], on the direct daemon socket
         * that carried it ([ackHeldStepWeightLocked]): a frame it confirms shows the motor had that weight after the
         * daemon ran the send. Only that send's: one for an earlier send, or another step load's, never counts.
         */
        var weightAck: LocalDaemonFailSafeClient.WeightAck? = null
        var successorCheck: SuccessorCheck? = null
        /** The intent [weightAck] is for, or -1 for none. */
        var weightAckSeq = -1L
        /** Whether the motor had its [weight] as it came in, with nothing sent or on its way since ([motorHasLoad]). */
        var weightAlreadyOn = false
        /**
         * The direct daemon socket open when [weightAlreadyOn] was judged (null: none). That counts only while it is still
         * the open one: a frame from it taken in after a new socket replaced it says nothing about the daemon there.
         */
        var weightAlreadyOnVia: WebSocket? = null
        /** The last answer given ("state:reason"), so the same one isn't sent on every frame. */
        var lastAnswer: String? = null
    }

    /**
     * The one Companion step load still followed (the newest wins), or a silent one the kiosk keeps for itself to hold
     * button engages ([RemoteStepLoad.kioskWeight], [RemoteStepLoad.weightUnknown]). Guarded by [telemetryLock].
     */
    @Volatile
    private var remoteStepLoad: RemoteStepLoad? = null

    private fun RemoteStepLoad.sessionChanged(): Boolean =
        (requireNoSession || sessionId != null) && sessionId != localEngine.getSessionState().activeSessionId

    /**
     * A Companion's step load (the embedded server's `step_load`): the attachment and weight of the
     * step it now shows, from a client that only asks. Sent as [setAccessoryUnlessLoaded] and a
     * flagged [setWeight] send them while the weight is off; while it may be on (or the board link is
     * down) nothing goes out and nothing is turned off: it is owed instead, like [applyWorkInWeight]'s
     * weight, and goes out on the first live frame reading the weight off with the board link up, the
     * attachment first ([deliverOwedRemoteAttachment], then [deliverOwedWeight]). Once one part is
     * owed the rest is too, so they land in that order. Not while reps are counted on what is shown,
     * locked, or during a refusal's backoff, as an owed weight.
     *
     * The newest step load wins: an earlier one still owing is told `superseded`. So does anything
     * newer for the motor: a weight of any kind (the kiosk's own Next, a +/- tap, Finish, another
     * client's weight: see [weightIntentSeq]), or an attachment picked by hand (the kiosk's or a
     * Companion's) when the attachment is all it still owes; with a weight still owed, the pick
     * replaces only the attachment ([dropRemoteStepAttachmentLocked]). A lifter switch drops it (`dropped`); a weight given for a lifter is theirs only
     * ([lifterWeightSeq]). A weight the motor already shows, or an attachment it already reports,
     * isn't sent again.
     *
     * [reply] gets every answer (`step_load_status`): the first before this returns,
     * the later ones as frames settle it ([settleRemoteStepLoad]). It is called under [telemetryLock]
     * (and, when a frame settles it, the frame admission lock), so it must only queue: no blocking, no
     * other lock. A step_load itself comes in on the embedded server's thread under [telemetryLock] only.
     */
    fun applyRemoteStepLoad(
        id: String,
        accessory: String?,
        weightLb: Double?,
        profileMode: String?,
        modifierPct: Int?,
        userId: String?,
        sessionId: String? = null,
        requireNoSession: Boolean = false,
        auto: RemoteAutoStep? = null,
        reply: (StepLoadStatus) -> Unit
    ) {
        fun refuse(reason: String, message: String = StepLoadStatus.reasonMessage(reason)) =
            refuseRemoteStepLoad(StepLoadStatus(id, StepLoadStatus.REFUSED, reason, message), reply)
        synchronized(telemetryLock) {
            if ((requireNoSession || sessionId != null) && sessionId != localEngine.getSessionState().activeSessionId) {
                val reason = StepLoadStatus.REASON_SESSION_CHANGED
                reply(StepLoadStatus(id, StepLoadStatus.DROPPED, reason, StepLoadStatus.reasonMessage(reason)))
                return
            }
            if (_uiStateFlow.value.authRequired) return refuse(StepLoadStatus.REASON_LOCKED)
            // Never owed with no link to the daemon: nothing might ever deliver it, so the Companion is told plainly.
            if (localDaemon.currentSocket() == null && !canSendMotorViaServer()) return refuse(StepLoadStatus.REASON_NO_MOTOR)
            val activeUserId = localEngine.getSessionState().activeUserId.takeIf { it.isNotBlank() }
            if (userId != null && userId != activeUserId) {
                val reason = StepLoadStatus.REASON_USER_CHANGED
                reply(StepLoadStatus(id, StepLoadStatus.DROPPED, reason, StepLoadStatus.reasonMessage(reason)))
                return
            }
            // A weight in an experimental mode while they are off ([profileMode], else the mode shown, which setWeight
            // sends then) is refused whole, attachment too, as an invalid profile is: taken, the weight would be owed
            // and never go out (setWeight refuses it every time), and the Companion told it loads once the weight is
            // off. Only after the lifter check, under the lock a lifter switch commits under, so a load for a lifter no
            // longer shown is still only dropped and never supersedes the step load of the lifter shown. Also when it is
            // the load the motor still has (a mode the daemon kept, turned off while the weight was on): the daemon puts
            // the motor back on standard before its next Weight On, so the step's set would never run in it, and taking
            // the step as loaded would say otherwise. The Companion is told why and what to change instead.
            if (weightLb != null && Units.isExperimentalMode(profileMode ?: _telemetryFlow.value.profileMode) &&
                !prefs.experimentalModesEnabled
            ) return refuse(StepLoadStatus.REASON_INVALID, StepLoadStatus.MESSAGE_EXPERIMENTAL_MODES_OFF)
            // The lifter's own step from a Companion, as its pick and weight were before step loads: a launch
            // restore still waiting never loads over it, nor does a lifter switch's remembered or suggested
            // weight ([lifterWeightChangeSeq]). Here, not under [weightSendLock] ([markLaunchRestoreTakenOver]).
            noteLifterTookOverLaunchRestore()
            if (weightLb != null) noteLifterWeightChange()
            val step = RemoteStepLoad(
                id, reply, activeUserId.orEmpty(), sessionId = sessionId, requireNoSession = requireNoSession
            )
            // A held step load it replaces whose hold must carry on: it still owed (this one may go out at once, ahead of
            // a frame showing its weight), its weight is still on its way to the motor, or it is an AUTO step's whose
            // weight isn't known — except when this step asks for no weight of its own and the AUTO hold's carried
            // weight was already confirmed on the current socket, so delivery tracking does not restart for it.
            val carried = supersedeRemoteStepLoadLocked()?.takeIf {
                it.holdsButton && (
                    it.owing || !it.weightShown ||
                        (it.weightUnknown && (weightLb != null || (it.weight != null && !heldWeightConfirmedOnCurrentSocket(it))))
                    )
            }
            remoteStepLoad = step
            // Checked once for both parts: under load, or with the board link down, both are owed. So are they
            // while reps are counted on what is shown (that set was lifted at the motor's load: a send would move
            // the set's next lift, a re-grip, to another load before it is logged) and during a refusal's backoff: the same
            // gates an owed load goes out under. And unless a fresh frame confirms the weight off: a stalled
            // stream's last "off" says nothing about the motor now, so the weight is owed, as its attachment is
            // ([sendCompanionPickLocked]), until a live frame reading it off delivers both. The board's count,
            // as in [deliverOwedWeight]: a +1 / −1 correction never holds back or releases a motor send.
            var owing = _uiStateFlow.value.authRequired || loadBlockedNow() || motorBoardLinkLost() ||
                setRepTracker.countedReps > 0 || monotonicNowMs() < loadRefusalRetryAtMs ||
                !weightOffConfirmed(monotonicNowMs())
            if (accessory != null && !attachmentSettledOn(accessory, motorReportedAccessory())) {
                if (!owing && sendCompanionPickLocked(accessory)) {
                    step.sentAccessory = accessory
                } else {
                    step.accessory = accessory
                    owing = true
                    // Newer than an attachment the kiosk still owes for what it shows, which would otherwise go
                    // out first on the weight-off frame ([resendPendingAttachment]) and could leave the motor on it.
                    step.resendBefore = pendingAttachmentResend
                    pendingAttachmentResend = null
                    // Declared while owed, as a sent one is: the daemon holds a Smart Handle/Bar button engage
                    // until it lands (a BAR step on HANDLES has the bar-tilt cutout disarmed). The kiosk's Weight On
                    // is refused until it goes out flagged ([remoteAttachmentHoldsEngageLocked]).
                    val before = PriorDeclaration(localDaemon.accessoryDeclaration().second)
                    declareAccessory(accessory)
                    step.declarationBefore = before
                }
            } else if (accessory != null) {
                // Already on the motor, nothing to send: still declared, as a Companion pick of the attachment the
                // motor has is, so a declaration left from before (another client moved the motor) no longer holds
                // a Smart Handle/Bar engage.
                declareAccessory(accessory)
            }
            synchronized(weightSendLock) {
                if (weightLb != null) {
                    step.hasWeight = true
                    val c = weightCommandFor(weightLb, profileMode, modifierPct)
                    step.weight = c
                    if (motorHasLoad(c)) {
                        // Already the motor's load: nothing to send, but it is the newest weight, so
                        // one owed before it no longer goes out. Its asked % is the one a weight change goes from.
                        noteDialShows(c)
                        // Already on the motor as lowered (a 185 lb step on a 100 lb top): said, once.
                        noteLoweredLoad(c, _uiStateFlow.value.weightLimits, handChange = false)
                        owedWeight = null
                        weightIntentSeq.incrementAndGet()
                        step.weightAlreadyOn = true
                        step.weightAlreadyOnVia = localDaemon.currentSocket()
                    } else {
                        val result = if (owing) MotorSend.REFUSED
                        else setWeight(
                            c.weightLb, c.mode, c.modifierPct, allowWhileEngaged = false, owedIfLinkLost = false,
                            askedModifierPct = c.askedModifierPct, askedWeightLb = c.askedWeightLb,
                            sizedUnderMaxLb = c.sizedUnderMaxLb
                        )
                        if (result != MotorSend.SENT) owedWeight = OwedWeight(weightIntentSeq.incrementAndGet(), c)
                    }
                    // For this lifter only, or for no lifter if there is none: a switch ends it
                    // ([endLifterWeightIntent]), and it never goes out once another is active
                    // ([dropOwedWeightForAnotherLifterLocked]).
                    recordLifterWeightLocked(
                        weightIntentSeq.get(), activeUserId.orEmpty(), pairRevision = null, sessionId = sessionId
                    )
                }
                step.seq = weightIntentSeq.get()
                step.owing = step.accessory != null || (step.hasWeight && owedWeight?.seq == step.seq)
            }
            step.reducedSet = if (sessionId != null && auto?.programLoadPct?.let { it < 100.0 } == true) {
                ReducedProgramSet(sessionId, step.userId, auto)
            } else null
            if (step.owing) answerRemoteStep(step, StepLoadStatus.OWED, owedReason(_telemetryFlow.value))
            else answerRemoteStep(step, StepLoadStatus.SENT)
            // It keeps that hold until the motor has its own weight, or, with none of its own, the earlier one's while that
            // is still the newest asked for (the supersede didn't drop it, and it may be on its way even if the earlier
            // step load still owed its attachment): a release now could reach the daemon before it. (Its own weight shown
            // means the motor took the newer load; across the kiosk's two links the order of the two isn't kept, as for
            // any two loads: limit 16.)
            if (carried != null) {
                step.holdsButton = true
                if (weightLb == null && carried.switchSeq != null && step.seq == carried.seq) {
                    step.switchSeq = carried.switchSeq
                }
                if (step.weight == null && carried.weight != null && step.seq == carried.seq) {
                    step.weight = carried.weight
                    // Set at its first settle if the earlier one owed (they were reset then).
                    step.weightOutAtMs = carried.weightOutAtMs
                    // Its own acknowledgement of that send, never the earlier one's ([ackHeldStepWeightLocked]).
                    step.weightAlreadyOn = carried.weightAlreadyOn
                    step.weightAlreadyOnVia = carried.weightAlreadyOnVia
                }
            }
            updateButtonEngageHoldLocked()
        }
    }

    /**
     * A Companion's step load refused ([status]: locked, no motor, or not valid). It still asks for a newer step,
     * so the step load before it is no longer the one shown and never goes out: it is superseded first, as a newer
     * accepted one would supersede it. Except one that owes nothing and holds the button for a weight the motor isn't
     * known to have yet ([heldStepWeightShown]): that weight is still the newest asked for and may be on its way, so it
     * stays, holding, until the motor has it (a release now could reach the daemon first); the next step load
     * supersedes it. One that still owes its attachment and holds the button for a weight it carried on with none of
     * its own (a Work-In partner's, an earlier step's) is superseded, but that weight stays held by a silent step load
     * that only waits for it ([heldWeightWaiterLocked]), as for a hand-picked attachment. So do the holds the kiosk
     * keeps for itself: one for a weight of its own ([RemoteStepLoad.kioskWeight]) while it holds (that weight
     * is still owed or on its way, whatever the Companion shows), and one for an AUTO step whose weight wasn't known
     * ([RemoteStepLoad.weightUnknown]): the motor still has the load from before that step, and a refused step load
     * moves nothing.
     *
     * Refused [StepLoadStatus.REASON_AUTO_UNKNOWN] (an AUTO step whose weight the kiosk couldn't work out yet), nothing
     * goes out and the motor keeps the previous step's load while the Companion shows the AUTO step: button engages are
     * held ([RemoteStepLoad.weightUnknown]) until a newer weight intent (the step sent again once its weight is known,
     * which then holds until the motor has that weight; another step's; the lifter's own weight; Finish) or a lifter
     * switch (a Companion that disconnects doesn't end it). The weight a hold it replaces still waits for is a weight
     * intent too, so it doesn't end it: the new hold takes that weight over and follows it as it goes out
     * ([followRemoteStepLoad]). A newer step load carries the hold on ([applyRemoteStepLoad]) until the motor has its
     * weight; one with no weight of its own (an attachment alone) waits for the weight taken over, if any, and else
     * releases it once that attachment is out. Takes [telemetryLock] itself.
     */
    fun refuseRemoteStepLoad(status: StepLoadStatus, reply: (StepLoadStatus) -> Unit) {
        synchronized(telemetryLock) {
            val previous = remoteStepLoad
            if (previous != null) settleRemoteStepLoadAnswer(_telemetryFlow.value, live = false)
            val weightUnknown = status.reason == StepLoadStatus.REASON_AUTO_UNKNOWN
            // A hold still waiting for a weight on its way or owed (a Work-In partner's, a Companion step's), which an
            // AUTO_UNKNOWN hold takes over if that weight is still the newest asked for.
            val waiting = remoteStepLoad?.takeIf {
                it === previous && it.holdsButton && it.weight != null && (it.owing || !it.weightShown)
            }
            val stillHolding = !weightUnknown && remoteStepLoad?.let {
                it === previous && (
                    it.weightUnknown || (it.kioskWeight && (it.owing || !it.weightShown)) ||
                        (it.holdsButton && !it.owing && !it.weightShown && it.weight != null)
                    )
            } == true
            if (!stillHolding) {
                val superseded = supersedeRemoteStepLoadLocked()
                // One that held the button for a weight it carried on with none of its own (a Work-In partner's, an
                // earlier step's), or for a pending Work-In switch decision, leaves that hold active as a silent
                // waiter, as for a hand-picked attachment.
                if (!weightUnknown && superseded != null && !superseded.hasWeight) {
                    remoteStepLoad = heldWeightWaiterLocked(superseded)
                }
            }
            if (weightUnknown) {
                // For the lifter shown (applyRemoteAutoStepLoad refuses it only for them), at the newest weight intent
                // now, read after the supersede (which moves it on if it dropped the replaced step load's own owed
                // weight): a weight the kiosk still owes is followed as it goes out, and one already on its way
                // doesn't end the hold.
                remoteStepLoad = RemoteStepLoad(id = "", reply = {}, userId = activeLifterKey(), weightUnknown = true).also {
                    it.seq = synchronized(weightSendLock) { weightIntentSeq.get() }
                    it.owing = true
                    it.holdsButton = true
                    // It also waits for that weight, so a step load that carries the hold on without a weight of its
                    // own (an attachment alone) still waits for it ([applyRemoteStepLoad]), as [heldWeightWaiterLocked]
                    // keeps one.
                    if (waiting != null && waiting.seq == it.seq) {
                        it.weight = waiting.weight
                        it.weightOutAtMs = waiting.weightOutAtMs
                        it.weightAlreadyOn = waiting.weightAlreadyOn
                        it.weightAlreadyOnVia = waiting.weightAlreadyOnVia
                    }
                }
            }
            updateButtonEngageHoldLocked()
        }
        reply(status)
    }

    /**
     * Under [telemetryLock]: holds Smart Handle / Bar button engages on the daemon
     * ([LocalDaemonFailSafeClient.setButtonEngageHold]) once a Companion's step load owes its attachment or weight
     * while reps are counted on the set shown (it waits for that set to be logged): a press would otherwise start a
     * set at the previous step's load. Not just until the reps are logged: held while that step load owes anything (a
     * lock or a refusal's backoff can still keep it from going out after the log, and a part the daemon refused and
     * the kiosk owes again brings it back), then until the motor has its weight ([RemoteStepLoad.weightShown], as
     * [heldStepWeightShown] tells: a frame after the daemon acknowledged its send on the direct socket), whichever
     * link carried it, so the release can't reach the daemon ahead of the weight. Without that, a weight sent
     * through server-app while the direct link was down was released on the next direct socket, ahead of the weight
     * server-app forwards on its own connection. One not settled [HELD_WEIGHT_LAND_MS] after it went out is sent
     * again on the direct socket ([resendHeldStepWeightLocked]); the hold still waits for the motor to have it, as a
     * stuck hold only refuses button engages, and an early one could start a set at the previous step's load. Its
     * attachment needs no such wait: it is declared (`expect_accessory`, replayed first on every direct socket), so
     * the daemon holds button engages until that attachment is the active one.
     *
     * A newer step load holds if reps are counted when it is owed, and carries on the hold of the one it replaces
     * ([applyRemoteStepLoad]); a refused step load or a hand-picked attachment leaves a weight still held for in
     * place ([refuseRemoteStepLoad], [heldWeightWaiterLocked]). A newer weight through the kiosk and a lifter switch
     * end it at once. The kiosk's Weight On is not held and still continues the set shown
     * ([remoteAttachmentHoldsEngageLocked]). Sent only on the kiosk's direct daemon link (server-app doesn't relay
     * it), and only when the value changes.
     *
     * The kiosk holds through the same step load, a silent one, for what it owes itself: a weight of its own (a Work-In
     * partner's, a lifter switch's, a coach load, a load the daemon refused), held from the moment it is sent or owed
     * until the motor has it ([holdButtonForKioskWeightLocked]); a Work-In rotation's weight from the moment its
     * lifter is shown until it is decided ([holdButtonUntilSwitchWeightLocked]); and an AUTO step a Companion shows
     * whose weight it couldn't work out, held until a newer weight intent ([refuseRemoteStepLoad]). The same release
     * applies.
     */
    private fun updateButtonEngageHoldLocked() {
        val step = remoteStepLoad
        if (step != null && step.owing && setRepTracker.countedReps > 0) step.holdsButton = true
        // An AUTO step whose weight isn't known holds for as long as it is current, its carried weight shown or not.
        localDaemon.setButtonEngageHold(
            step != null && step.holdsButton && (step.owing || !step.weightShown || step.weightUnknown)
        )
    }

    /**
     * Under [telemetryLock]: whether the Work-In pairing a partner's weight at [seq] was sent for ([lifterWeightSeq],
     * [lifterWeightPairRevision]) has stopped or been replaced since, as [dropOwedWeightForAnotherLifterLocked] reads
     * it for an owed one.
     */
    private fun partnerPairingEndedLocked(seq: Long): Boolean = synchronized(weightSendLock) {
        val revision = lifterWeightPairRevision
        seq == lifterWeightSeq && revision != null && revision != localEngine.workInRevision()
    }

    /**
     * Under [telemetryLock]: whether the newest weight intent is still a Work-In partner's weight for [userId], sent
     * for the pairing as it is now ([registerLifterWeightIntent] with its revision: no Companion's, coach's or
     * remembered weight for them registers one), which an advance that sends no weight of its own adopts.
     */
    private fun partnerRotationWeightNewestLocked(userId: String): Boolean = synchronized(weightSendLock) {
        val revision = lifterWeightPairRevision
        weightIntentSeq.get() == lifterWeightSeq && lifterWeightUserId == userId &&
            revision != null && revision == localEngine.workInRevision()
    }

    /**
     * Under [telemetryLock], as the kiosk's Weight On is tapped: the attachment a Companion's step load still owes
     * (declared, not yet sent), if the engage must wait for it. It is never handed to the engage, which sends a
     * held change without require_disengaged (a Companion attachment goes out flagged or not at all, as its picks
     * do), and the set must not start on the old attachment either: the tap is refused, and a weight-off frame
     * sends the attachment flagged ([deliverOwedRemoteAttachment]). Changes nothing.
     *
     * Null (the engage goes ahead) while reps are counted on what is shown, or with the board link down: the set
     * shown goes on at the load it was lifted at, attachment included, and the step stays owed. Null too for a
     * step load not followed ([followRemoteStepLoad]) or for another lifter.
     */
    private fun remoteAttachmentHoldsEngageLocked(): String? {
        val step = remoteStepLoad ?: return null
        val accessory = step.accessory ?: return null
        if (setRepTracker.countedReps > 0 || motorBoardLinkLost()) return null
        if (!followRemoteStepLoad(step)) return null
        if (step.userId != activeLifterKey() || step.sessionChanged()) return null
        return accessory
    }

    /**
     * Under [telemetryLock]: whether the motor reports [accessory] ([reported]) and nothing queued here will move it
     * off: no attachment owed for what is shown ([pendingAttachmentResend]), and no change the accessory gate holds
     * or has in flight for another one. Only then does a Companion's step attachment need no send.
     */
    private fun attachmentSettledOn(accessory: String, reported: String?): Boolean {
        if (!accessory.equals(reported, ignoreCase = true)) return false
        pendingAttachmentResend?.let { if (!it.accessory.equals(accessory, ignoreCase = true)) return false }
        motorAccessoryGate.pending?.let { if (!it.equals(accessory, ignoreCase = true)) return false }
        return motorAccessoryGate.target?.equals(accessory, ignoreCase = true) != false
    }

    /**
     * Whether the motor has [c] and nothing asked of it since is another load: the daemon's own last frame (the
     * local link's while it is up, else the last live one the server relayed) shows it, and so does the copy shown, which
     * [setWeight] sets as it sends. The copy alone can show a load the daemon then refused (nothing puts it back);
     * the frame alone can predate a newer send. A frame replaces the copy as a whole, so both can show [c] while a
     * send of another load ([lastWeightSend], not yet retired by a frame showing it) is still landing: then the
     * motor may end on that one, and [c] is not taken as its load. Nor while any send since a frame last showed one
     * go in asked for another load ([otherLoadSinceShown], as [oweRefusedWeight] reads it), even one a refusal
     * already used up: that one may still go in after the frame, and a refusal of [c], or a weight owed, must stay
     * owed, which it can't once this takes over the intent. Under [weightSendLock].
     */
    private fun motorHasLoad(c: WeightCommand): Boolean {
        if (otherLoadSinceShown) return false
        lastWeightSend?.let { if (!it.command.isSameLoadAs(c)) return false }
        val reported = currentConnectionMotorFrame() ?: return false
        return c.isShownBy(reported) && c.isShownBy(_telemetryFlow.value)
    }

    /**
     * The attachment the daemon's own last frame reports, as [motorHasLoad] reads it ([currentConnectionMotorFrame]).
     * Null if none.
     */
    private fun motorReportedAccessory(): String? = currentConnectionMotorFrame()?.accessory

    /**
     * The daemon's own last frame on the current connection: the local link's while it is up, else the last live one
     * the server relayed on this socket since the daemon's last daemon_status. Never a frame the server replayed from
     * its cache (it can predate a daemon restart), nor one from a socket that has since closed (the motor may have
     * changed meanwhile): null until the current connection's first frame.
     */
    private fun currentConnectionMotorFrame(): TelemetryFrame? =
        if (localDaemon.currentSocket() != null) {
            localDaemon.lastLocalTelemetry.value?.takeIf { localDaemon.hasReconciledCurrentConnection() }
        } else {
            lastServerLiveFrame
        }

    /**
     * Why a step load waits now, for its `owed` answer: the board link is down, the weight may be on, or
     * (with the weight off) the set shown has reps not logged yet.
     */
    private fun owedReason(frame: TelemetryFrame): String = when {
        frame.linkLost || motorBoardLinkLost() -> StepLoadStatus.REASON_LINK_LOST
        !frame.weightEnabled && !isWeightCurrentlyEngaged() && setRepTracker.countedReps > 0 -> StepLoadStatus.REASON_SET_UNLOGGED
        else -> StepLoadStatus.REASON_ENGAGED
    }

    /**
     * Under [telemetryLock], as a newer step load comes in: the one before is settled (it may have
     * gone out since the last frame), and if it still owes anything, that is dropped (its weight is no
     * longer the newest) and its Companion told `superseded`. It leaves the button-engage hold to its
     * caller, which must call [updateButtonEngageHoldLocked] once the newer step load (if any) is in
     * place, so a hold that carries on isn't released and set again in between. Returns the step load
     * it superseded: null if there was none, or the settle ended it (another lifter's, or a newer weight).
     */
    private fun supersedeRemoteStepLoadLocked(): RemoteStepLoad? {
        val previous = remoteStepLoad ?: return null
        settleRemoteStepLoadAnswer(_telemetryFlow.value, live = false)
        if (remoteStepLoad !== previous) return null
        // Its owed weight is dropped in the same weightSendLock hold that stops following it. An engage's
        // [carryOwedWeight] (which holds weightSendLock but not telemetryLock) then sees either the step, whose owed
        // attachment keeps its weight back, or no owed weight of it: never the weight with the step gone, which it
        // would send ahead of the enable with the attachment still the old one.
        synchronized(weightSendLock) {
            if (previous.hasWeight && owedWeight?.seq == previous.seq && weightIntentSeq.get() == previous.seq) {
                owedWeight = null
                weightIntentSeq.incrementAndGet()
            }
            remoteStepLoad = null
        }
        abandonRemoteStepAttachmentLocked(previous)
        if (previous.owing) answerRemoteStep(previous, StepLoadStatus.SUPERSEDED)
        return previous
    }

    /**
     * Under [telemetryLock]: [step]'s owed attachment won't go out (a newer step load, a lifter switch,
     * a newer weight). Its declaration is undone if it is still the one the daemon has and the kiosk
     * hasn't declared the same attachment for itself since, so button engages aren't held for it.
     */
    private fun abandonRemoteStepAttachmentLocked(step: RemoteStepLoad) {
        val accessory = step.accessory ?: return
        step.accessory = null
        val before = step.declarationBefore
        step.declarationBefore = null
        val (declared, current) = localDaemon.accessoryDeclaration()
        if (before != null && declared && current == accessory) declareAccessory(before.accessory)
        if (pendingAttachmentResend == null) pendingAttachmentResend = step.resendBefore
        step.resendBefore = null
    }

    /**
     * Under [telemetryLock]: an attachment picked by hand (the kiosk's or a Companion's) is newer than
     * the one a Companion's step load still owes, which no longer goes out. If that was all it owed,
     * its Companion is told `superseded`.
     */
    private fun dropRemoteStepAttachmentLocked() {
        val step = remoteStepLoad ?: return
        if (step.accessory == null) return
        step.accessory = null
        val weightOwed = synchronized(weightSendLock) {
            step.hasWeight && owedWeight?.seq == step.seq && weightIntentSeq.get() == step.seq
        }
        if (!weightOwed) {
            remoteStepLoad = heldWeightWaiterLocked(step)
            answerRemoteStep(step, StepLoadStatus.SUPERSEDED)
        }
        updateButtonEngageHoldLocked()
    }

    /**
     * Under [telemetryLock], for [step] no longer followed (its attachment replaced by a hand pick, or superseded by a
     * refused step load): if it holds the button for a weight that is still the newest asked for and that the motor
     * hasn't shown yet (its own that went out, or one it carried on), or for a pending Work-In switch decision
     * ([RemoteStepLoad.switchSeq]) at the newest weight intent for the active lifter, returns a silent step load that
     * keeps the hold, as [step] would have: a release now could reach the daemon before it. Its Companion hears
     * nothing more. Else null.
     */
    private fun heldWeightWaiterLocked(step: RemoteStepLoad): RemoteStepLoad? {
        if (!step.holdsButton) return null
        val detached = step.sessionChanged()
        synchronized(weightSendLock) {
            if (weightIntentSeq.get() != step.seq) return null
            // Only a weight already in flight can outlive the session. Never carry an unsent command.
            if (detached && owedWeight?.seq == step.seq) return null
            if (detached && step.weight != null && !step.weightShown) detachedWeightSeq = step.seq
        }
        if (step.userId != activeLifterKey()) return null
        val waitWeight = step.weight?.takeIf { !step.weightShown }
        val waitSwitchSeq = step.switchSeq.takeUnless { detached }
        if (waitWeight == null && waitSwitchSeq == null) return null
        return RemoteStepLoad(
            step.id,
            reply = {},
            userId = step.userId,
            kioskWeight = waitWeight == null && waitSwitchSeq != null,
            switchSeq = waitSwitchSeq,
            sessionId = step.sessionId.takeUnless { detached },
            requireNoSession = step.requireNoSession && !detached
        ).also {
            it.seq = step.seq
            it.holdsButton = true
            it.owing = waitWeight == null && waitSwitchSeq != null
            it.weight = waitWeight
            if (waitWeight != null) {
                it.weightOutAtMs = step.weightOutAtMs
                it.weightAck = step.weightAck
                it.weightAckSeq = step.weightAckSeq
                it.weightAlreadyOn = step.weightAlreadyOn
                it.weightAlreadyOnVia = step.weightAlreadyOnVia
            }
            it.lastAnswer = step.lastAnswer
        }
    }

    /**
     * Called by [handleTelemetryFrame], under [telemetryLock], for a live [frame], before
     * [deliverOwedWeight]: sends the attachment a Companion's step load owes, under the gates an owed
     * weight goes out under (the weight reads off with the board link up, no reps counted on what is
     * shown, unlocked, the hardware connected, no refusal's backoff, no unresolved engage), as
     * [setAccessoryUnlessLoaded] sends it. Dropped once the frame shows the motor on it already.
     * One that is no longer current is left to [settleRemoteStepLoad].
     */
    private fun deliverOwedRemoteAttachment(frame: TelemetryFrame, sourceSwitched: Boolean) {
        val step = remoteStepLoad ?: return
        val accessory = step.accessory ?: return
        if (!followRemoteStepLoad(step)) return
        if (step.userId != activeLifterKey() || step.sessionChanged()) return
        if (attachmentSettledOn(accessory, frame.accessory)) {
            step.accessory = null
            return
        }
        // The board's count, as in [deliverOwedWeight].
        if (sourceSwitched || frame.weightEnabled || frame.linkLost || setRepTracker.countedReps > 0) return
        val ui = _uiStateFlow.value
        if (ui.authRequired || !ui.hardwareConnected || monotonicNowMs() < loadRefusalRetryAtMs) return
        if (isWeightCurrentlyEngaged() || motorBoardLinkLost() || loadBlockedNow()) return
        if (sendCompanionPickLocked(accessory)) {
            step.sentAccessory = accessory
            step.accessory = null
        }
    }

    /**
     * Under [telemetryLock]: whether the attachment [step] sent is owed again: a daemon refusal of it left the kiosk
     * owing it ([pendingAttachmentResend], which also puts it in the accessory gate), or the gate still holds it.
     * Forgotten once [frame] shows the motor on it with nothing owed.
     */
    private fun stepAttachmentReowed(step: RemoteStepLoad, frame: TelemetryFrame): Boolean {
        val sent = step.sentAccessory ?: return false
        val reowed = pendingAttachmentResend?.accessory?.equals(sent, ignoreCase = true) == true ||
            motorAccessoryGate.pending?.equals(sent, ignoreCase = true) == true
        if (!reowed && sent.equals(frame.accessory, ignoreCase = true)) step.sentAccessory = null
        return reowed
    }

    /**
     * Under [telemetryLock]: moves [step] past its own owed weight's delivery ([owedWeightDelivered]:
     * that send is still its weight, and went out just now, [RemoteStepLoad.weightOutAtMs]; its weight becomes what
     * went out, [OwedWeightDelivery.command]), and an AUTO step's hold past the drop of an owed weight it took over
     * ([partnerWeightDiscarded]), and returns whether it is still the newest weight intent.
     */
    private fun followRemoteStepLoad(step: RemoteStepLoad): Boolean = synchronized(weightSendLock) {
        owedWeightDelivered?.let {
            if (it.fromSeq == step.seq) {
                step.seq = it.toSeq
                step.weightOutAtMs = monotonicNowMs()
                // What went out, which a frame must show to settle it (standard, if experimental modes were turned off).
                if (step.weight != null) step.weight = it.command
            }
        }
        // An AUTO step's hold whose carried weight was dropped while owed: no longer that weight's, but still the AUTO
        // step's, whose weight isn't known.
        partnerWeightDiscarded?.let { (from, to) ->
            if (step.weightUnknown && step.seq == from) {
                step.seq = to
                step.weight = null
            }
        }
        weightIntentSeq.get() == step.seq
    }

    /**
     * Called under [telemetryLock] by [handleTelemetryFrame] for a live daemon [frame] ([live]), after
     * [deliverOwedWeight], and as a lifter switch is published, with the copy shown (not [live]): tells
     * the Companion whose step load it is what became of it. Another lifter now: `dropped`. Something newer for the motor: `superseded`
     * (only if it still owed something). Otherwise `owed` while a part is, and `sent` once none is;
     * owed again if the daemon refused a part that went out. Then the button-engage hold follows it
     * ([updateButtonEngageHoldLocked]), also as reps are counted on the set shown.
     */
    private fun settleRemoteStepLoad(frame: TelemetryFrame, live: Boolean, publishHold: Boolean = true) {
        settleRemoteStepLoadAnswer(frame, live)
        if (publishHold) updateButtonEngageHoldLocked()
    }

    /**
     * [settleRemoteStepLoad]'s settling and answer, before the hold follows it. [live]: [frame] is a live daemon frame,
     * not the copy shown ([_telemetryFlow], which a send updates before the motor has it): only such a frame can show
     * its weight on the motor ([RemoteStepLoad.weightShown]).
     */
    private fun settleRemoteStepLoadAnswer(frame: TelemetryFrame, live: Boolean) {
        val step = remoteStepLoad ?: return
        val followed = followRemoteStepLoad(step)
        // A held AUTO weight dropped over reps ([heldAutoDroppedSeq]) never goes out, and a Work-In partner's
        // weight whose pairing has stopped or been replaced since is no longer theirs to wait for, nor to send
        // again ([resendHeldStepWeightLocked]), as an owed one would no longer go out
        // ([dropOwedWeightForAnotherLifterLocked]). The kiosk's own plain hold for either ends, as a superseded
        // one; any other that carried it on as the weight it waits for, with none of its own, waits for it no
        // more: a Companion's or a waiter then releases, while a switch's not decided yet and an AUTO step's whose
        // weight isn't known stay owed, and held, with nothing to send.
        val autoDropped = followed && synchronized(weightSendLock) { heldAutoDroppedSeq == step.seq }
        if (autoDropped && !step.hasWeight) step.weight = null
        val pairingEnded = followed && step.weight != null && !step.hasWeight && partnerPairingEndedLocked(step.seq)
        val plainKioskHold = step.kioskWeight && step.switchSeq == null
        if (pairingEnded && !plainKioskHold) step.weight = null
        val current = followed && !((autoDropped || pairingEnded) && plainKioskHold)
        // A weight an AUTO step whose weight isn't known carried on is owed, and goes out, as the one it replaced.
        val carries = step.hasWeight || step.kioskWeight || (step.weightUnknown && step.weight != null)
        val weightOwed = current && carries &&
            synchronized(weightSendLock) { owedWeight?.seq == step.seq }
        // One whose weight isn't known, or not decided yet (a switch's), stays owed while it is current: nothing it
        // waits for can go out. One that carried on a weight is held all the same ([updateButtonEngageHoldLocked]),
        // but that weight is waited for, and sent again, as any held one.
        val owingNow = step.accessory != null || weightOwed || (current && stepAttachmentReowed(step, frame)) ||
            (current && ((step.weightUnknown && step.weight == null) || step.switchSeq != null))
        val userChanged = step.userId != activeLifterKey()
        when {
            userChanged || step.sessionChanged() -> {
                // End the Companion request, but keep the button held for a sent weight.
                remoteStepLoad = if (userChanged) null else heldWeightWaiterLocked(step)
                abandonRemoteStepAttachmentLocked(step)
                val reason = if (userChanged) StepLoadStatus.REASON_USER_CHANGED
                    else StepLoadStatus.REASON_SESSION_CHANGED
                if (step.owing || owingNow) answerRemoteStep(step, StepLoadStatus.DROPPED, reason)
            }
            !current -> {
                remoteStepLoad = null
                abandonRemoteStepAttachmentLocked(step)
                if (step.owing) answerRemoteStep(step, StepLoadStatus.SUPERSEDED)
            }
            owingNow -> {
                step.owing = true
                step.weightOutAtMs = null
                step.weightShown = false
                // Its own weight owed (refused, or still behind its attachment) goes out again, with an acknowledgement
                // of its own. Owing only its attachment, it keeps what it knows of its weight: nothing sends that again
                // (one already on the motor, or one sent and acknowledged before the attachment was owed again).
                if (weightOwed) {
                    step.weightAlreadyOn = false
                    step.weightAckSeq = -1L
                }
                answerRemoteStep(step, StepLoadStatus.OWED, owedReason(frame))
            }
            else -> {
                step.owing = false
                if (step.weightOutAtMs == null) step.weightOutAtMs = monotonicNowMs()
                // Gone out: the daemon is asked to acknowledge it, if the direct socket carried it (again on a later
                // frame if it couldn't be yet).
                if (step.holdsButton && !step.weightShown) ackHeldStepWeightLocked(step)
                if (live && !step.weightShown) step.weightShown = heldStepWeightShown(step, frame)
                // A re-grip continues the counted set while the next load waits. Only a live
                // report of the replacement load can change what a new engagement will remember.
                if (live && step.hasWeight && !frame.linkLost && step.weight?.isShownBy(frame) == true &&
                    (step.reducedSet != null || setRepTracker.countedReps == 0)
                ) reducedProgramSet = step.reducedSet
                answerRemoteStep(step, StepLoadStatus.SENT)
            }
        }
    }

    /**
     * Whether the motor has had [step]'s weight, for a live [frame]: none to wait for; it had it as the step load came
     * in, with nothing on its way ([RemoteStepLoad.weightAlreadyOn]), and [frame] shows it; or a frame after the
     * daemon acknowledged its last send on the direct socket showed it ([RemoteStepLoad.weightAck]). Never on a
     * `link_lost` frame, whose values the daemon kept from before (not the motor's now). A frame alone doesn't do:
     * one built before a load still on its way (60 lb on the motor, 30 lb on its way through server-app, then 60 lb
     * again) shows the weight before the motor has it again. Nor does a frame after a send through server-app: no
     * acknowledgement there orders the two, so that weight is sent again on the direct socket once
     * [HELD_WEIGHT_LAND_MS] is up ([resendHeldStepWeightLocked]), and its acknowledgement then settles it. An
     * acknowledgement (or a weight already on as the step load came in) counts only while its socket is still the open
     * one, and only on a frame that shows the weight: one confirmed on a socket that closed before it was taken in says
     * nothing about the daemon on its successor (a restarted daemon may have another load), whose own send and
     * acknowledgement settle it instead.
     */
    private fun heldStepWeightShown(step: RemoteStepLoad, frame: TelemetryFrame): Boolean {
        val weight = step.weight ?: return true
        if (frame.linkLost || !weight.isShownBy(frame)) return false
        return heldWeightConfirmedOnCurrentSocket(step)
    }

    /**
     * Whether [step]'s weight acknowledgement (or already-on judgement) belongs to the direct daemon socket open now
     * (or server link when both were judged without a direct socket): a socket that closed since says nothing about the
     * daemon on its successor.
     */
    private fun heldWeightConfirmedOnCurrentSocket(step: RemoteStepLoad): Boolean {
        val ws = localDaemon.currentSocket()
        // Judged with another direct socket open: the resend and its acknowledgement settle it instead.
        if (step.weightAlreadyOn) return step.weightAlreadyOnVia === ws
        val ack = step.weightAck ?: return false
        return step.weightAckSeq == step.seq && ack.confirmed && ack.ws === ws
    }

    /**
     * Under [telemetryLock], once held [step]'s weight has gone out: if the direct daemon socket open now carried the
     * send of its intent ([RemoteStepLoad.seq], still the last, [lastWeightSend]), a ping follows it there, whose
     * acknowledgement settles it ([heldStepWeightShown]). Its own, for that send: one it already has for it is kept,
     * and one that couldn't be had (no live UI, [LocalDaemonFailSafeClient.pingAfter]) is tried again on a later
     * frame; without one, [resendHeldStepWeightLocked] sends the weight again.
     */
    private fun ackHeldStepWeightLocked(step: RemoteStepLoad) {
        if (step.weight == null || step.weightAlreadyOn) return
        val ws = localDaemon.currentSocket() ?: return
        if (step.weightAckSeq == step.seq && step.weightAck?.ws === ws) return
        if (!localDaemon.isUiAlive()) return
        val sent = synchronized(weightSendLock) { lastWeightSend?.takeIf { it.seq == step.seq && it.via === ws } } ?: return
        val ack = localDaemon.pingAfter(ws) { sent.command.isShownBy(it) } ?: return
        step.weightAck = ack
        step.weightAckSeq = sent.seq
    }

    private class SuccessorCheck(
        val sessionId: String,
        val startedAtMs: Long,
        val ack: LocalDaemonFailSafeClient.WeightAck
    )

    /**
     * A session change leaves only the button hold, never permission to replay the old command.
     * After the normal landing interval, confirm the load now displayed by the direct daemon.
     * A pong and matching weight-off telemetry must belong to this socket and session.
     */
    private fun confirmSuccessorLoadLocked(step: RemoteStepLoad, ws: WebSocket, frame: TelemetryFrame, now: Long) {
        if (activeTelemetrySource != TelemetrySource.LOCAL || setRepTracker.setReps > 0) return
        val session = localEngine.getSessionState().activeSessionId ?: return
        val load = weightCommandFor(frame.targetWeightLb, frame.profileMode, frame.modifierPct)
        if (!deliverableCommand(load).isShownBy(frame)) return
        val check = step.successorCheck
        if (check != null && check.sessionId == session && check.ack.ws === ws && check.ack.shows(frame)) {
            if (check.ack.confirmed && localDaemon.currentSocket() === ws) {
                step.weightShown = true
                step.successorCheck = null
                updateButtonEngageHoldLocked()
                return
            }
            if (now - check.startedAtMs < HELD_WEIGHT_LAND_MS) return
        }
        val ack = localDaemon.pingAfter(ws) { !it.weightEnabled && load.isShownBy(it) } ?: return
        step.successorCheck = SuccessorCheck(session, now, ack)
    }

    /**
     * Called by [handleTelemetryFrame], under [telemetryLock], for a live [frame] after [settleRemoteStepLoad]: the
     * weight a held Companion step load waits for, still not settled [HELD_WEIGHT_LAND_MS] after it went out (a slow or
     * lost forward through server-app, say, or one through server-app at all, which nothing orders frames after:
     * [heldStepWeightShown]), goes out again, flagged, on the kiosk's direct daemon socket, and again every
     * [HELD_WEIGHT_LAND_MS] while it is still not settled, each send with an acknowledgement of its own
     * ([ackHeldStepWeightLocked]). Under [deliverOwedWeight]'s gates (a frame that came in fresh, reading the weight
     * off with the board link up, no reps counted on what is shown, unlocked, no refusal's backoff, no engage request
     * unresolved), with a live UI (the ping that acknowledges it feeds the daemon's watchdog), and not while that
     * weight is owed (owed, [deliverOwedWeight] sends it). The same weight again with the weight off changes nothing
     * on the motor, and the daemon refuses it while engaged, which owes it again. The hold stays until a frame after
     * an acknowledgement shows it. Not while the direct link is down: the hold then stays, and a later frame tries
     * again. As an owed weight does, it goes out over a load another client picked meanwhile (still the newest the
     * kiosk asked for). Nothing to do on most frames.
     */
    private fun resendHeldStepWeightLocked(frame: TelemetryFrame, sourceSwitched: Boolean, arrivedAtMs: Long) {
        val step = remoteStepLoad ?: return
        if (!step.holdsButton || step.owing || step.weightShown) return
        val held = step.weight ?: return
        val outAtMs = step.weightOutAtMs ?: return
        val now = monotonicNowMs()
        if (now - outAtMs < (heldWeightLandMsForTest ?: HELD_WEIGHT_LAND_MS)) return
        val ws = localDaemon.currentSocket() ?: return
        // Only for a daemon known to hold button engages: one without the command ignores the hold, so a resend
        // would only go out over a load another client picked since (sent once, as on `main`). Not known yet for this
        // socket: asked (a later frame sends it once it is).
        if (holdSupport?.let { it.ws === ws && it.supported } != true) {
            probeHoldSupport(ws, now)
            return
        }
        if (!localDaemon.isUiAlive()) return
        if (sourceSwitched || frame.weightEnabled || frame.linkLost || setRepTracker.countedReps > 0) return
        if ((now - arrivedAtMs) !in 0L..MotorAccessoryGate.TELEMETRY_FRESH_MS) return
        val ui = _uiStateFlow.value
        if (ui.authRequired || !ui.hardwareConnected || now < loadRefusalRetryAtMs) return
        if (isWeightCurrentlyEngaged() || motorBoardLinkLost() || loadBlockedNow()) return
        // Its lifter's only (a switch drops it at the next settle).
        if (step.userId != activeLifterKey() || step.sessionChanged()) return
        // Probing and publishing a button hold take daemon locks, outside weightSendLock.
        if (step.seq == detachedWeightSeq) {
            if (followRemoteStepLoad(step)) confirmSuccessorLoadLocked(step, ws, frame, now)
            return
        }
        // Within the daemon's range as it is now, as an owed weight goes out ([carryOwedWeight]), and in standard if
        // experimental modes were turned off since ([setWeight] sends none then): the hold waits for that.
        val c = deliverableCommand(held)
        synchronized(weightSendLock) {
            // Still the newest weight intent, or it isn't this step load's to send (the next settle ends it).
            if (weightIntentSeq.get() != step.seq || owedWeight?.seq == step.seq || staleSessionWeightLocked(step.seq)) return
            // Nor a Work-In partner's weight once its pairing has stopped or been replaced (the next settle ends it).
            val revision = lifterWeightPairRevision
            if (step.seq == lifterWeightSeq && revision != null && revision != localEngine.workInRevision()) return
            // Nor a held AUTO weight dropped over reps ([heldAutoDroppedSeq]), whatever holds it.
            if (heldAutoDroppedSeq == step.seq) return
            // Nor a held AUTO weight with reps already on the set (added by hand too): retire it as owed delivery does.
            if (step.seq == heldAutoWeightSeq && setRepTracker.setReps > 0) {
                heldAutoDroppedSeq = step.seq
                if (!_uiStateFlow.value.authRequired) _effectsFlow.tryEmit(KioskEffect.ShowMessage(AUTO_WEIGHT_READ_NOT_LOADED))
                return
            }
            if (!sendWeightOn(ws, viaLocal = true, c, requireDisengaged = true)) return
            // Its own new intent, which the step load follows, still for its lifter only ([lifterWeightSeq]),
            // and still a held AUTO weight if it was one ([heldAutoWeightSeq]).
            val seq = noteWeightSent(ws, now, c, requireDisengaged = true)
            if (step.seq == lifterWeightSeq) lifterWeightSeq = seq
            if (step.seq == heldAutoWeightSeq) heldAutoWeightSeq = seq
            step.seq = seq
        }
        step.weight = c
        step.weightOutAtMs = now
        step.weightAlreadyOn = false
        ackHeldStepWeightLocked(step)
        _telemetryFlow.update { it.copy(targetWeightLb = c.weightLb, profileMode = c.mode, modifierPct = c.modifierPct) }
        noteDialShows(c)
        // Said if it wasn't when it first went out ([noteLoweredLoad] says a load once).
        noteLoweredLoad(c, _uiStateFlow.value.weightLimits, handChange = false)
        carried(true)
        afterHeldWeightResendForTest?.invoke()
    }

    /** Unit tests only: runs under [telemetryLock] after each resend, so a test can stop further ones before the next frame. */
    @Volatile
    internal var afterHeldWeightResendForTest: (() -> Unit)? = null

    /** Unit tests only: replaces [HELD_WEIGHT_LAND_MS], so a test's own pauses can't start a resend (or so one starts soon). */
    @Volatile
    internal var heldWeightLandMsForTest: Long? = null

    /** Under [telemetryLock]: [step]'s Companion is told [state] ([reason]), unless that was its last answer. */
    private fun answerRemoteStep(step: RemoteStepLoad, state: String, reason: String? = null) {
        // The kiosk's own silent ones have no Companion to tell: nothing built on every frame they are settled on.
        if (step.kioskWeight || step.weightUnknown) return
        val key = "$state:${reason.orEmpty()}"
        if (step.lastAnswer == key) return
        step.lastAnswer = key
        val message = when {
            reason != null -> StepLoadStatus.reasonMessage(reason)
            state == StepLoadStatus.SUPERSEDED -> StepLoadStatus.MESSAGE_SUPERSEDED
            else -> StepLoadStatus.MESSAGE_SENT
        }
        step.reply(StepLoadStatus(step.id, state, reason, message))
    }

    /**
     * A Work-In partner's weight the kiosk's own log sent, or owed (a `setWeight` that returned
     * [MotorSend.SENT], or owed it while the board link is down), is for [lifterId] only
     * ([lifterWeightSeq]), as [applyWorkInWeight]'s is: if [seq] (the [weightIntentSeq] that send
     * took itself) is still the newest weight. A daemon refusal's owed copy then never goes out
     * for another lifter ([dropOwedWeightForAnotherLifterLocked]). Takes [weightSendLock]: callable
     * under [telemetryLock], never under [weightSendLock].
     */
    private fun registerLifterWeightIntent(lifterId: String, seq: Long, pairRevision: Long?) = synchronized(weightSendLock) {
        if (lifterId.isNotBlank() && weightIntentSeq.get() == seq) {
            recordLifterWeightLocked(seq, lifterId, pairRevision)
        }
    }

    /**
     * Under [telemetryLock], in the same block as a routine advance that sent a Work-In partner's load
     * for the next step ([sentSeq], the [weightIntentSeq] that send took) but didn't show that step (a
     * change asked for meanwhile superseded it): the partner's load for the step still shown ([load]),
     * owed for [lifterId] only, so the next weight-off frame ([deliverOwedWeight]) or the kiosk's own
     * engage ([carryOwedWeight]) puts it back. Until then the motor holds the next-step load: with both
     * steps on the same attachment, a Smart Handle press before that frame would engage at it, so button
     * engages are held until it is back ([holdButtonForKioskWeightLocked]). Nothing if
     * another weight came after that send (a newer load is the motor's to keep), [lifterId] no longer
     * lifts, or Work-In is off. Owed for [lifterId] alone, not for the Work-In pair: it is their own
     * load for the step still shown, so a Work-In stop (or a stop and restart) before it goes out keeps
     * it while they stay the engine's active lifter ([activeLifterKey]); another lifter picked on the
     * kiosk ([endLifterWeightIntent]), or any newer load, still ends it. In place of the change's own
     * [settleChangeWeight], which would drop it again: true if owed.
     */
    private fun oweShownPartnerLoadLocked(lifterId: String, load: WeightCommand, sentSeq: Long): Boolean {
        if (localEngine.workInRevision() == null) return false
        val owed = synchronized(weightSendLock) {
            if (weightIntentSeq.get() != sentSeq || localEngine.getSessionState().activeUserId != lifterId) return false
            val seq = weightIntentSeq.incrementAndGet()
            // No pair revision: a Work-In stop must not drop the active lifter's own restore.
            recordLifterWeightLocked(seq, lifterId, pairRevision = null)
            OwedWeight(seq, load).also { owedWeight = it }
        }
        changeWeightSeqAtStart = null
        // Held until it is back on the motor: a press would otherwise start the set shown at the next step's load.
        holdButtonForKioskWeightLocked(lifterId, owed.seq)
        return true
    }

    private fun recordLifterWeightLocked(seq: Long, lifterId: String, pairRevision: Long?, sessionId: String? = null) {
        lifterWeightSessionId = sessionId
        lifterWeightSeq = seq
        lifterWeightUserId = lifterId
        lifterWeightPairRevision = pairRevision
    }

    /**
     * Runs [send] (a [setWeightTracked] of a weight for [lifterId] alone: a Work-In partner's, a lifter switch's
     * remembered or suggested one) only while [lifterId] is still the active lifter, and, if it made a new weight
     * intent (sent, or owed), registers that one for [lifterId] only ([registerLifterWeightIntent]); button engages are
     * then held until the motor has it ([holdButtonForKioskWeightLocked]). The check, the send and the registration are
     * one step under [telemetryLock], the lock [switchUser] holds while it publishes the active
     * lifter and ends the old intent ([endLifterWeightIntent]): a switch lands either before it
     * (nothing goes out or is owed: [MotorSend.REFUSED]) or after it (the registered intent is
     * ended, so a refusal's owed copy is dropped). The intent is the one the send took itself, not
     * [weightIntentSeq] read afterwards: another thread's weight (say a +/-5 tap) can go out in
     * between, and must not be scoped to this lifter, or picking another lifter would drop it. A
     * send no link took and nothing owed registers nothing, so an older weight is never scoped to
     * this lifter. Never call it under [weightSendLock] (lock order: telemetryLock, then weightSendLock).
     * [stillValid] is checked in the same step too (false: [MotorSend.REFUSED], nothing sent): a
     * caller's own conditions, such as the set it was logged on still being shown. It must not
     * suspend or take another lock than the engine's state lock.
     */
    private fun sendLifterWeight(
        lifterId: String,
        workIn: Boolean = false,
        stillValid: () -> Boolean = { true },
        send: () -> WeightSendResult
    ): WeightSendResult =
        synchronized(telemetryLock) {
            if (lifterId.isBlank() || localEngine.getSessionState().activeUserId != lifterId) {
                return WeightSendResult(MotorSend.REFUSED, null)
            }
            val revision = if (workIn) localEngine.workInRevision() ?: return WeightSendResult(MotorSend.REFUSED, null) else null
            if (!stillValid()) return WeightSendResult(MotorSend.REFUSED, null)
            val sent = send()
            afterLifterWeightSendForTest?.invoke()
            val seq = sent.seq
            if (sent.result != MotorSend.REFUSED && seq != null) {
                registerLifterWeightIntent(lifterId, seq, revision)
                // The lifter's weight, sent or owed: button engages are held until the motor has it.
                holdButtonForKioskWeightLocked(lifterId, seq)
            }
            sent
        }

    /**
     * What [setWeightTracked] did, and the [weightIntentSeq] it took (sent, or owed), or null if none.
     * [cutDown]: refused because the range or the mode would have sent less or more than asked.
     * [notOwedForBoardLink]: not sent, shown or owed (the caller asked not to owe it), because the
     * motor reports its board link down.
     * [command] and [limits]: the normalized command and the [WeightLimits] used when it was built, if reached.
     * [dialShown]: true once the optimistic dial update and [noteDialShows] ran for [command].
     */
    private class WeightSendResult(
        val result: MotorSend,
        val seq: Long?,
        val cutDown: Boolean = false,
        val notOwedForBoardLink: Boolean = false,
        val command: WeightCommand? = null,
        val limits: WeightLimits? = null,
        val dialShown: Boolean = false
    )

    /** Unit tests only: runs once [sendLifterWeight]'s send is done, before its weight is scoped to the lifter. */
    @Volatile
    internal var afterLifterWeightSendForTest: (() -> Unit)? = null

    /**
     * A weight intent that sends nothing itself ([settleChangeWeight], a finish, or another client's
     * workout start or session for another lifter: [createSessionUnlessLoaded]'s gated case): see
     * [weightIntentSeq].
     */
    private fun bumpWeightIntent() {
        synchronized(weightSendLock) { weightIntentSeq.incrementAndGet() }
    }

    /**
     * Held while a `set_weight` is handed to a socket and recorded as [lastWeightSend] ([setWeight],
     * [carryOwedWeight]), and while a refusal is matched against that record ([oweRefusedWeight]):
     * the daemon refuses a flagged load before it even queues it, so on loopback its reply can be
     * in on the link's reader thread before the sending thread is past the send, and it must find
     * that send recorded. Also guards [owedWeight]. Taken after [frameAdmissionLock], the accessory
     * gate's lock and [telemetryLock], never before them; nothing under it takes another lock (a
     * send only queues on its socket).
     */
    private val weightSendLock = Any()

    /**
     * A `set_weight` that went out: its [weightIntentSeq], connection, time, whether it was flagged,
     * and [lastWeightLoad] as it went out ([loadBefore]), with the link whose frame had shown that
     * load go in by then ([loadBeforeShownOn], or null: see [lastWeightLoadShownOn]).
     */
    private class WeightSend(
        val seq: Long,
        val via: WebSocket,
        val atMs: Long,
        val requireDisengaged: Boolean,
        val command: WeightCommand,
        val loadBefore: WeightCommand?,
        val loadBeforeShownOn: WebSocket?
    )

    /** The last `set_weight` that went out ([setWeight], [carryOwedWeight]). Guarded by [weightSendLock]. */
    private var lastWeightSend: WeightSend? = null

    /**
     * Whether a live frame ([settleTapBase]: one late enough, or a server one since its daemon link changed,
     * [settleTapBaseOnNextFrame]) settled [lastWeightSend]: a change of the lifter's own goes from the load shown
     * alone again ([tapBaseLocked]). Cleared by every send ([noteWeightSent]). Guarded by [weightSendLock].
     */
    private var lastWeightSendSettled = false

    /**
     * The server's daemon link changed since [lastWeightSend] went out on it ([retireTapBaseFrom]): the next live
     * server frame while that socket is still the current one settles it, however soon ([settleTapBase]). Until
     * then a change of the lifter's own still goes from the lighter of it and the load shown, which can be from
     * before the change. Cleared by every send ([noteWeightSent]). Guarded by [weightSendLock].
     */
    private var settleTapBaseOnNextFrame = false

    /**
     * The load of the last `set_weight` that went out, unless the daemon refused it (then the one
     * before it again), or null before the first: the load the motor should be on once that is in.
     * Guarded by [weightSendLock].
     */
    private var lastWeightLoad: WeightCommand? = null

    /**
     * The link on which a live frame showed [lastWeightLoad]'s send go in ([retireShownWeightSend]),
     * or null if none did yet. Every later frame on that link was built after it, so one showing
     * another load shows a newer send. Guarded by [weightSendLock].
     */
    private var lastWeightLoadShownOn: WebSocket? = null

    /**
     * Whether a `set_weight` for another load than the one before it went out ([noteWeightSent])
     * since a frame last showed the kiosk's newest send go in ([retireShownWeightSend]). Until one
     * does, any of those sends can be the motor's load, whatever an older frame shows, and a
     * refusal names no send, so it can be matched to a later one than it answers: [lastWeightSend]
     * only keeps the newest, and its [WeightSend.loadBefore] only the one before. Stays set through
     * refusals. Guarded by [weightSendLock].
     */
    private var otherLoadSinceShown = false

    /**
     * A weight the daemon refused, owed while it is still the newest ([seq] = [weightIntentSeq]). [heldAuto]: a held
     * AUTO step's weight ([loadAutoWeightHeldLocked]), which, unlike the kiosk's other owed weights, never goes out
     * once reps are on the set shown, counted by hand too ([heldAutoOwedOverHandRepsLocked]).
     */
    private class OwedWeight(val seq: Long, val command: WeightCommand, val heldAuto: Boolean = false)

    /**
     * The [weightIntentSeq] a held AUTO step's weight last went out under ([loadAutoWeightHeldLocked], or again as
     * owed): a refusal of that send owes it as [OwedWeight.heldAuto]. Guarded by [weightSendLock].
     */
    private var heldAutoWeightSeq = -1L

    /**
     * The [weightIntentSeq] of the last held AUTO weight dropped over reps ([heldAutoOwedOverHandRepsLocked]): it
     * stays the newest intent, but never goes out, so a hold that waits for it stops waiting on the next settle
     * ([settleRemoteStepLoadAnswer]) instead of sending it again. Guarded by [weightSendLock].
     */
    private var heldAutoDroppedSeq = -1L

    /**
     * Under [weightSendLock]: whether [owed] is a held AUTO step's weight and reps are on the set shown, counted by
     * the board or added by hand. Then it is dropped, and the lifter told, as its first load would have been: that
     * set was lifted at the lowest weight, and is logged at the weight shown, so it must not change under it. Only
     * for that weight: the kiosk's other owed weights go by the board's count alone, so a tap never holds one back.
     */
    private fun heldAutoOwedOverHandRepsLocked(owed: OwedWeight): Boolean {
        if (!owed.heldAuto || setRepTracker.setReps <= 0) return false
        owedWeight = null
        heldAutoDroppedSeq = owed.seq
        if (!_uiStateFlow.value.authRequired) _effectsFlow.tryEmit(KioskEffect.ShowMessage(AUTO_WEIGHT_READ_NOT_LOADED))
        return true
    }

    /**
     * The weight of what is shown that the daemon refused (require_disengaged: ENGAGED or
     * LINK_LOST), still to go out once the weight reads off with the board link up
     * ([deliverOwedWeight]), or ahead of the kiosk's next engage ([carryOwedWeight]). Guarded by
     * [weightSendLock].
     */
    private var owedWeight: OwedWeight? = null

    /**
     * An owed weight that went out: the [weightIntentSeq] it was owed under, the one its send took, and what went out
     * ([command]: in standard if experimental modes were turned off while it was owed, see [deliverableCommand]).
     */
    private class OwedWeightDelivery(val fromSeq: Long, val toSeq: Long, val command: WeightCommand)

    /**
     * [c] as the kiosk may send it now, within the daemon's range as it is now ([weightCommandFor], clamped for the
     * profile it goes out in, so a range lowered since never caps a standard weight for the experimental mode; [c] was
     * clamped as it was taken in, so one already capped for its experimental mode then keeps that, erring lighter): an
     * experimental mode goes out in standard once experimental modes are turned
     * off, as the opt-out does for the motor's weight while it is off ([syncExperimentalModesToDaemon]). For a weight the
     * kiosk already took on (owed, or a held step weight sent again), which [setWeight] would otherwise refuse each
     * time, leaving it owed (and a held step load's button hold on) for good: also one owed because it was asked for in
     * an experimental mode with them already off (any "disabled" message is shown only as it came in). And for a Work-In
     * partner's rotation weight, which goes out in the mode the set was lifted in: the set stays logged in its own mode.
     */
    private fun deliverableCommand(
        c: WeightCommand,
        experimentalOn: Boolean = prefs.experimentalModesEnabled,
        limits: WeightLimits = _uiStateFlow.value.weightLimits
    ): WeightCommand =
        if (Units.isExperimentalMode(c.mode) && !experimentalOn) {
            // The profile first, then the clamp: an experimental mode's own (lower) cap must not cut the standard weight.
            withBarMove(withAsked(weightCommandFor(c.weightLb, STANDARD_PROFILE, 0, limits), null, c.askedWeightLb, c.sizedUnderMaxLb), c.barMove)
        } else {
            // From the % it went out with (never heavier than when it was taken in), still telling what was asked.
            withBarMove(
                withAsked(weightCommandFor(c.weightLb, c.mode, c.modifierPct, limits), c.askedModifierPct, c.askedWeightLb, c.sizedUnderMaxLb),
                c.barMove
            )
        }

    /**
     * [c] with [askedPct] (effective for its mode) and [askedLb] as what was asked, where more than [c] says: for the
     * notice and for a later weight change ([askedPctShown]). The load sent is [c]'s.
     */
    private fun withAsked(c: WeightCommand, askedPct: Int?, askedLb: Double? = null, sizedUnderMaxLb: Double? = null): WeightCommand {
        // Off the Tonal ([weightCommandFor]: the motor's lowest weight, standard) that weight is what is asked, not a
        // lowering of the step's (a dumbbell's) weight or %: nothing asked rides on it, so no "over the limit" or
        // "trimmed" notice ([noteLoweredLoad]) names a weight that was never for the cables.
        if (offTonalLoad()) return c
        val pct = askedPct?.let { Units.effectiveModifierPct(c.mode, it) }?.takeIf { it > c.askedModifierPct } ?: c.askedModifierPct
        val lb = askedLb?.takeIf { it.isFinite() && it > c.askedWeightLb } ?: c.askedWeightLb
        // A load sized again under a range that rose since (an owed one) still goes out as first sized: the lower top
        // is the one that explains it.
        val sized = sizedUnderMaxLb?.takeIf { it.isFinite() && it < c.sizedUnderMaxLb } ?: c.sizedUnderMaxLb
        return if (pct == c.askedModifierPct && lb == c.askedWeightLb && sized == c.sizedUnderMaxLb) c
        else WeightCommand(c.weightLb, c.mode, c.modifierPct, pct, lb, sized, c.barMove)
    }

    /** [c] marked as loading a Smart Bar move or not ([WeightCommand.barMove]); [c] itself for null. */
    private fun withBarMove(c: WeightCommand, barMove: Boolean?): WeightCommand =
        if (barMove == null || c.barMove == barMove) c
        else WeightCommand(c.weightLb, c.mode, c.modifierPct, c.askedModifierPct, c.askedWeightLb, c.sizedUnderMaxLb, barMove)

    /**
     * Whether the step or exercise change whose load this thread is sending moves to a Smart Bar move (null: none
     * running). Its load goes out before the new move is shown ([applyExerciseChange], a logged set's advance), so a
     * lowered-load notice said as it goes out would otherwise count it in the previous move's numbers (per cable for a
     * bar step, or twice a handle step's). [setWeightTracked] marks the command with it ([WeightCommand.barMove]).
     * Read when the load is worked out: a launch restore picks its exercise inside its send.
     */
    private val noticeBarMove = ThreadLocal<(() -> Boolean)?>()

    /** Runs [block], the send of a change's load, with [noticeBarMove] as [barMove] (unchanged for null). */
    private inline fun <T> withNoticeBarMove(noinline barMove: (() -> Boolean)?, block: () -> T): T {
        if (barMove == null) return block()
        val before = noticeBarMove.get()
        noticeBarMove.set(barMove)
        try {
            return block()
        } finally {
            noticeBarMove.set(before)
        }
    }

    /**
     * The last owed weight that went out ([deliverOwedWeight], [carryOwedWeight]), so a Companion's
     * step load whose weight it was still counts it as its own ([followRemoteStepLoad]). Guarded by
     * [weightSendLock].
     */
    private var owedWeightDelivered: OwedWeightDelivery? = null

    /**
     * Whether [msg] (a set_weight refusal, code ENGAGED or LINK_LOST, unmarked) answers this kiosk's
     * last weight, sent without require_disengaged on the server socket [via] just now
     * ([MotorAccessoryGate.REFUSAL_MATCH_MS]): the lifter's own pick (+/-, keypad). `server-app`
     * forwards every client set_weight flagged, so either its own engaged check (to the sender only)
     * or the daemon (ENGAGED, or LINK_LOST with its board link down) refused it. If so, that send is
     * used up and the motor kept its load ([lastWeightLoad] goes back to the one before). Nothing is
     * owed (the lifter's own pick never is) and no backoff starts. "Keep Weight Changes" doesn't carry it either
     * ([WeightCarry.refused]). Takes [weightSendLock], then, once that is free, [telemetryLock].
     */
    private fun takeUnflaggedWeightRefusal(via: WebSocket, msg: WsInboundMessage.ServerError): Boolean {
        if (msg.command != "set_weight" || (msg.code != LOAD_REFUSED_ENGAGED && msg.code != LOAD_REFUSED_LINK_LOST)) return false
        val now = monotonicNowMs()
        val refusedSeq = synchronized(weightSendLock) {
            val sent = lastWeightSend ?: return false
            if (sent.via !== via || sent.requireDisengaged || (now - sent.atMs) !in 0L..MotorAccessoryGate.REFUSAL_MATCH_MS) {
                return false
            }
            lastWeightSend = null
            lastWeightLoad = sent.loadBefore
            lastWeightLoadShownOn = sent.loadBeforeShownOn
            sent.seq
        }
        // Outside [weightSendLock]: [telemetryLock] is always taken before it. The change noted its carry in the same
        // [telemetryLock] section that sent it, so it is there by now.
        synchronized(telemetryLock) { weightCarry.refused(refusedSeq) }
        return true
    }

    /** Unit tests only: whether a refusal's backoff holds the kiosk's automatic loads now ([loadRefusalRetryAtMs]). */
    internal fun loadRefusalBackoffForTest(): Boolean = monotonicNowMs() < loadRefusalRetryAtMs

    /**
     * Unit tests only: keeps a running refusal backoff ([loadRefusalRetryAtMs]) going for the
     * longest backoff from now, so a slow test step can't outlast it on the real clock. Checked and
     * extended in one step: false (nothing changed) if no backoff was running.
     */
    internal fun holdLoadRefusalBackoffForTest(): Boolean = synchronized(telemetryLock) {
        val now = monotonicNowMs()
        if (now >= loadRefusalRetryAtMs) return@synchronized false
        loadRefusalRetryAtMs = now + LOAD_REFUSAL_BACKOFF_MAX_MS
        true
    }

    /**
     * Whether the kiosk itself confirms the weight off now ([weightOffConfirmed]): the local link's
     * frames are stamped here by a collector of their own, after the daemon client has them.
     */
    internal fun weightOffConfirmedForTest(): Boolean = weightOffConfirmed(monotonicNowMs())

    /**
     * Unit tests only: [weightOffConfirmed] 1 ms after the latest frame that still counts, so that
     * frame is fresh however slow the test ran. False when no frame counts (its stamp was cleared).
     */
    internal fun weightOffConfirmedRightAfterLastFrameForTest(): Boolean = weightOffConfirmed(lastFrameAtMs() + 1L)

    /** Unit tests only: the weight still owed after a refusal ([owedWeight]), if any. */
    internal fun owedWeightForTest(): Double? = owedLoadForTest()?.first

    /** Unit tests only: as [owedWeightForTest], with the owed load's profile and effective modifier. */
    internal fun owedLoadForTest(): Triple<Double, String, Int>? = synchronized(weightSendLock) {
        owedWeight?.takeIf { it.seq == weightIntentSeq.get() }?.command?.let { Triple(it.weightLb, it.mode, it.modifierPct) }
    }

    /** Unit tests only: runs once a socket took a `set_weight`, before it is recorded (see [noteWeightSent]). */
    @Volatile
    internal var afterWeightSentForTest: (() -> Unit)? = null

    /** Unit tests only: runs in [setWeightTracked] after [noteDialShows], before the socket send. */
    @Volatile
    internal var afterDialShownBeforeSendForTest: (() -> Unit)? = null

    /**
     * Under [weightSendLock], right after [via] took [command] (handed to it at [atMs], before the
     * send): the newest weight now ([weightIntentSeq]), recorded as [lastWeightSend] before the lock
     * is let go, so a refusal of it, however soon it comes back, is matched against it
     * ([oweRefusedWeight]).
     */
    private fun noteWeightSent(via: WebSocket, atMs: Long, command: WeightCommand, requireDisengaged: Boolean): Long {
        afterWeightSentForTest?.invoke()
        val seq = weightIntentSeq.incrementAndGet()
        if (lastWeightLoad?.isSameLoadAs(command) == false) otherLoadSinceShown = true
        lastWeightSend = WeightSend(
            seq, via, atMs, requireDisengaged, command,
            loadBefore = lastWeightLoad, loadBeforeShownOn = lastWeightLoadShownOn
        )
        lastWeightLoad = command
        lastWeightLoadShownOn = null
        lastWeightSendSettled = false
        settleTapBaseOnNextFrame = false
        return seq
    }

    /**
     * [weightIntentSeq] as [sendAttachmentAndWeight] started on a change, or null; settled by the
     * change's caller in the same [telemetryLock] block ([settleChangeWeight]).
     */
    private var changeWeightSeqAtStart: Long? = null

    /**
     * Under [telemetryLock], as the change [sendAttachmentAndWeight] sent is shown ([shown]) or not.
     * Shown with a weight of its own: that one is the newest already. Shown without one: a weight
     * owed for what was shown before doesn't apply to it. Not shown, though its weight went out: a
     * refusal of that weight must leave nothing owed for the step still shown. Not shown, and its
     * weight went nowhere: a weight owed for the step still shown is still owed.
     */
    private fun settleChangeWeight(shown: Boolean) {
        val atStart = changeWeightSeqAtStart ?: return
        changeWeightSeqAtStart = null
        val sentItsOwn = weightIntentSeq.get() != atStart
        if (shown != sentItsOwn) bumpWeightIntent()
    }

    /**
     * What [setWeight] sends for [weightLb] in [profileMode] at [modifierPct] (each null: the one
     * shown): never outside the daemon's range ([KioskUiState.weightLimits]): the base within it, and the mode's
     * extra trimmed so the peak is too ([Units.capModifierPct]). A step advance compares it with the load shown to tell whether the next
     * set changes the load.
     */
    private fun weightCommandFor(
        weightLb: Double,
        profileMode: String?,
        modifierPct: Int?,
        limits: WeightLimits = _uiStateFlow.value.weightLimits
    ): WeightCommand {
        // An off-Tonal exercise: only the motor's lowest weight, in standard, whatever was asked for. Every load
        // (a step's, a lifter's, a +/- tap's, a phone's, a partner's, an owed one) is worked out here, so none gets
        // past it.
        if (offTonalLoad()) return WeightCommand(limits.minLb, STANDARD_PROFILE, 0)
        val current = _telemetryFlow.value
        val mode = profileMode ?: current.profileMode
        // No % given in the mode shown: the % asked for the load shown, not a trim of it ([askedPctShown]).
        val effMod = Units.effectiveModifierPct(
            mode,
            modifierPct ?: if (mode.equals(current.profileMode, ignoreCase = true)) askedPctShown(current) else current.modifierPct
        )
        // The lifter's base (within the range); a mode's extra is trimmed to fit, never the base (Tonal's own rule).
        val base = Units.clampWeightForDynamicMode(weightLb, mode, effMod, limits)
        return WeightCommand(base, mode, Units.capModifierPct(base, mode, effMod, limits), effMod, weightLb, limits.maxLb)
    }

    /**
     * The exercise a motor load being worked out on this thread is for, when that isn't the exercise shown: a change's
     * target while it sends its load ([sendAttachmentAndWeight]), the next step a set-logged advance compares or
     * sends, a phone's next step for a Work-In partner. Null (unset): the exercise shown. Set only around blocks that
     * don't suspend ([loadingFor]), so it never leaks to another coroutine on the thread.
     */
    private val loadTarget = ThreadLocal<LoadTarget?>()

    /** [exerciseId]: the exercise a load is for (null: none known, so not off-Tonal). */
    private class LoadTarget(val exerciseId: String?)

    /** Runs [block] with loads worked out for [exerciseId] ([loadTarget]); not inline, so [block] can't suspend. */
    private fun <T> loadingFor(exerciseId: String?, block: () -> T): T {
        val before = loadTarget.get()
        loadTarget.set(LoadTarget(exerciseId))
        try {
            return block()
        } finally {
            loadTarget.set(before)
        }
    }

    /**
     * Whether the load being worked out now is for an off-Tonal exercise ([OffTonal]): the one [loadTarget] names, else
     * the exercise shown. Such a load is only ever the motor's lowest weight ([weightCommandFor]).
     */
    private fun offTonalLoad(): Boolean {
        val ui = _uiStateFlow.value
        val target = loadTarget.get()
        val exercise = if (target != null) target.exerciseId?.let { id -> ui.exercises.firstOrNull { it.id == id } } else ui.activeExercise
        return OffTonal.isOffTonal(exercise)
    }

    /** Whether the exercise [ui] shows is done off the Tonal ([OffTonal]): no Weight On, no button engage, lowest weight. */
    fun offTonalShown(ui: KioskUiState = _uiStateFlow.value): Boolean = OffTonal.isOffTonal(ui.activeExercise)

    /**
     * Under [telemetryLock]: tells the daemon whether the exercise shown is done off the Tonal, so it holds handle / bar
     * button engages while it is ([LocalDaemonFailSafeClient.setOffTonalStep]; sent only on a change). On every frame
     * and as a step, exercise or workout change is shown; [early] as a change to an off-Tonal exercise sends its load,
     * so the hold is in place before that exercise shows (a change that isn't shown clears it on the next frame).
     */
    private fun syncOffTonalHoldLocked(early: Boolean = false) {
        localDaemon.setOffTonalStep(early || offTonalShown())
    }

    /** When the lowest weight last went out for an off-Tonal exercise (monotonic ms); see [keepOffTonalAtLowestLocked]. */
    @Volatile
    private var offTonalCorrectedAtMs = Long.MIN_VALUE / 2

    /**
     * How long the motor's lowest weight, in standard, may read engaged on an off-Tonal exercise before the kiosk
     * turns it off ([keepOffTonalAtLowestLocked]): past the daemon's whole confirmation of a refused handle press's
     * disengage (3 s, its HELD_PRESS_CONFIRM_CAP_SEC), so that press is left to the daemon. Unit tests shorten it.
     */
    @Volatile
    internal var offTonalLowestEngagedGraceMs = OFF_TONAL_LOWEST_ENGAGED_GRACE_MS

    /** Since when live frames have read the lowest weight engaged on an off-Tonal exercise (monotonic ms), or null. */
    @Volatile
    private var offTonalLowestEngagedSinceMs: Long? = null

    /** When an off-Tonal exercise's WEIGHT OFF last went out (monotonic ms); see [keepOffTonalAtLowestLocked]. */
    @Volatile
    private var offTonalWeightOffAtMs = Long.MIN_VALUE / 2

    /**
     * Under [telemetryLock], for a live [frame]: while an off-Tonal exercise is shown, the motor is kept at its lowest
     * weight. If the frame reads another load with the weight off (a load that went out but whose change wasn't shown,
     * a lifter's tap that raced a step change, an older phone's step load, the exercise's place edited while shown),
     * the lowest weight goes out again, at most once a second. Not while the board link is down.
     *
     * If the frame reads the weight on with another load (another client engaged it: a web Companion on a home server
     * showing a Tonal exercise, an older phone), the kiosk turns the weight off, at most once a second, and says it is
     * doing so (a request, not a confirmed off: the dial shows the weight on until a frame reads it off, and the kiosk
     * says so if no route took the WEIGHT OFF, as for the lifter's own): nothing should pull on the cables on a move
     * done off the Tonal, and a WEIGHT OFF is always safe. The lowest weight in standard at 0% gets the same once it
     * has read engaged for [offTonalLowestEngagedGraceMs]: until then it is taken for the board's own engage on a
     * handle press the daemon refuses (the daemon sends and confirms its own disengage, and a WEIGHT OFF on top would
     * only make it confirm again); one still on after that is an app's own engage at that weight (no disengage
     * follows it), or a refused press the daemon couldn't turn off.
     */
    private fun keepOffTonalAtLowestLocked(frame: TelemetryFrame) {
        if (!offTonalShown()) {
            offTonalLowestEngagedSinceMs = null
            return
        }
        val minLb = _uiStateFlow.value.weightLimits.minLb
        val now = monotonicNowMs()
        if (frame.targetWeightLb == minLb && frame.profileMode.equals(STANDARD_PROFILE, ignoreCase = true) && frame.modifierPct == 0) {
            if (!frame.weightEnabled || frame.linkLost) {
                offTonalLowestEngagedSinceMs = null
                return
            }
            val since = offTonalLowestEngagedSinceMs ?: now.also { offTonalLowestEngagedSinceMs = it }
            if (now - since < offTonalLowestEngagedGraceMs) return
            turnOffTonalWeightOffLocked(now)
            return
        }
        offTonalLowestEngagedSinceMs = null
        if (frame.weightEnabled && !frame.linkLost) {
            turnOffTonalWeightOffLocked(now)
            return
        }
        if (frame.weightEnabled || frame.linkLost || isWeightCurrentlyEngaged() || motorBoardLinkLost() || loadBlockedNow()) return
        if (now - offTonalCorrectedAtMs < OFF_TONAL_CORRECTION_INTERVAL_MS) return
        offTonalCorrectedAtMs = now
        setWeight(minLb, STANDARD_PROFILE, 0, allowWhileEngaged = false, owedIfLinkLost = false, byLifter = false)
    }

    /**
     * Under [telemetryLock]: the WEIGHT OFF [keepOffTonalAtLowestLocked] sends, at most once a second, and the notice
     * that the kiosk is turning the weight off. Sent as the lifter's own is, telling them if no route took it
     * ([disableWeight]'s reportIfUnanswered), since they were told it is on its way.
     */
    private fun turnOffTonalWeightOffLocked(now: Long) {
        if (now - offTonalWeightOffAtMs < OFF_TONAL_CORRECTION_INTERVAL_MS) return
        offTonalWeightOffAtMs = now
        disableWeight(reportIfUnanswered = true)
        _effectsFlow.tryEmit(KioskEffect.ShowMessage(OffTonal.WEIGHT_TURNING_OFF))
    }

    /**
     * @param allowWhileEngaged false for a load the kiosk makes by itself (a step, exercise or
     *   workout change, a Work-In partner's weight, a suggested or remote weight): refused if the
     *   weight reads on, and sent with require_disengaged, so the daemon refuses it too if the weight
     *   is engaged by the time it runs ([handleLoadRefusal]), or its motor board link is down. While
     *   the daemon reports that link down it isn't sent at all ([MotorSend.NO_LINK]): it is owed
     *   instead, as if the daemon had refused it with LINK_LOST ([oweWeightUntilLinkBack]), unless
     *   [owedIfLinkLost] is false. True (the default) for the lifter's own +/-, mode and keypad:
     *   those adjust the lift in hand.
     * @param owedIfLinkLost false for a weight whose caller deals with the board link being down
     *   itself: a step, exercise or workout change's own (see [sendAttachmentAndWeight]: the change
     *   is held, and the lifter told), the engine's Work-In partner weight (the set's log follows it
     *   up), a phone's Work-In partner weight ([applyWorkInWeight] owes it and tells the lifter
     *   itself), one a refusal left owed ([deliverOwedWeight]), and a coach weight target, or a coach
     *   step not scoped to the engine's lifter (one only a server shows, or with no lifter active)
     *   ([executeCoachAction]: approved for one lifter, and a held load can outlast them).
     * @param byLifter true for a weight, mode or modifier the lifter set themselves (defaults to
     *   [allowWhileEngaged]; the overload pill and a phone's weight pass true): the launch restore never replaces it
     *   ([noteLifterTookOverLaunchRestore]). The kiosk's own buttons (+/-, keypad, mode pills, modifier)
     *   pass false and note it themselves once the change took effect ([sendHandChangeLocked]).
     * @param askedModifierPct the % a command worked out before [modifierPct] was trimmed from ([Units.capModifierPct]):
     *   the one-time notice says the mode's extra was trimmed.
     * @param askedWeightLb the weight a command worked out before was lowered from (the range's top): the notice says so.
     * @return [MotorSend.REFUSED] if locked, or the weight reads on with `allowWhileEngaged = false`;
     *   [MotorSend.NO_LINK] if no link was up to carry it; [MotorSend.SENT] otherwise.
     */
    fun setWeight(
        weightLb: Double,
        profileMode: String? = null,
        modifierPct: Int? = null,
        allowWhileEngaged: Boolean = true,
        owedIfLinkLost: Boolean = true,
        byLifter: Boolean = allowWhileEngaged,
        askedModifierPct: Int? = null,
        askedWeightLb: Double? = null,
        sizedUnderMaxLb: Double? = null
    ): MotorSend = setWeightTracked(
        weightLb, profileMode, modifierPct, allowWhileEngaged, owedIfLinkLost, byLifter,
        askedModifierPct = askedModifierPct, askedWeightLb = askedWeightLb, sizedUnderMaxLb = sizedUnderMaxLb
    ).result

    /**
     * [setWeight], also returning the [weightIntentSeq] this send took itself (under
     * [weightSendLock], as a socket took it, or as it was owed while the board link is down), or
     * null if it took none ([sendLifterWeight]).
     * @param refuseIfCutDown refuse, sending and showing nothing, a weight the daemon's range or the
     *   mode would change ([weightCommandFor]: anything but [weightLb] itself, which the caller passes as
     *   the dial sends it): a coach load the lifter tapped.
     * @param maxPeakLb if non-null, refuse before sending when the final normalized command's
     *   [totalLoadLb] exceeds this peak (so a second normalization after a limit change cannot raise a
     *   selected +/- tap load, while downward caps remain permitted).
     */
    private fun setWeightTracked(
        weightLb: Double,
        profileMode: String?,
        modifierPct: Int?,
        allowWhileEngaged: Boolean,
        owedIfLinkLost: Boolean = true,
        byLifter: Boolean = allowWhileEngaged,
        refuseIfCutDown: Boolean = false,
        maxPeakLb: Double? = null,
        handChange: Boolean = false,
        askedModifierPct: Int? = null,
        askedWeightLb: Double? = null,
        sizedUnderMaxLb: Double? = null
    ): WeightSendResult {
        beforeSetWeightForTest?.invoke()
        if (_uiStateFlow.value.authRequired) return WeightSendResult(MotorSend.REFUSED, null)
        // A coach load ([refuseIfCutDown]) is refused up front if it would be cut down, the weight is on,
        // or the board link is down and it isn't to be owed; the cut-down check runs again below, against
        // the command that is sent. (Its caller counts it as the lifter's change only once it took effect.)
        // Not cut down: exactly as asked. The caller passes the load as the dial sends it (on its half
        // pounds, or a range end that isn't on one, say a 60.3 LB top, as itself), so any other is a change.
        val cutsDown = { sent: Double -> sent != weightLb }
        if (refuseIfCutDown) {
            if (cutsDown(weightCommandFor(weightLb, profileMode, modifierPct).weightLb)) {
                return WeightSendResult(MotorSend.REFUSED, null, cutDown = true)
            }
            if (!allowWhileEngaged && isWeightCurrentlyEngaged()) return WeightSendResult(MotorSend.REFUSED, null)
            if (!allowWhileEngaged && !owedIfLinkLost && motorBoardLinkLost()) {
                return WeightSendResult(MotorSend.NO_LINK, null, notOwedForBoardLink = true)
            }
        }
        if (byLifter) {
            noteLifterTookOverLaunchRestore()
            noteLifterWeightChange()
        }
        if (!allowWhileEngaged && isWeightCurrentlyEngaged()) return WeightSendResult(MotorSend.REFUSED, null)

        // Never send outside the daemon's range: it would refuse, after the optimistic update
        // below already showed the refused weight.
        val limits = _uiStateFlow.value.weightLimits
        // [askedModifierPct]: a command worked out before (a step, an owed or partner weight) passes the % it trimmed.
        val command = withBarMove(
            withAsked(weightCommandFor(weightLb, profileMode, modifierPct, limits), askedModifierPct, askedWeightLb, sizedUnderMaxLb),
            noticeBarMove.get()?.invoke()
        )
        // An off-Tonal exercise: the lifter's own change (a mode, a phone) loads the lowest weight only. A +/- tap
        // says so itself ([stepWeight]: it passes the load already worked out, with byLifter false).
        if (byLifter && offTonalLoad() && (weightLb != command.weightLb || (profileMode ?: command.mode) != command.mode)) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(OffTonal.MOTOR_STAYS_AT_LOWEST))
        }
        if (Units.isExperimentalMode(command.mode) && !prefs.experimentalModesEnabled) {
            _effectsFlow.tryEmit(
                KioskEffect.ShowMessage("Experimental resistance modes are disabled. Opt in under Admin & System settings.")
            )
            return WeightSendResult(MotorSend.REFUSED, null)
        }
        // A load the lifter approved as shown: refused, not sent lower, if the range or the mode cuts it down.
        if (refuseIfCutDown && cutsDown(command.weightLb)) {
            return WeightSendResult(MotorSend.REFUSED, null, cutDown = true)
        }
        // A +/- tap must not send a heavier motor peak than the load it selected.
        if (maxPeakLb != null && totalLoadLb(command) > maxPeakLb) {
            return WeightSendResult(MotorSend.REFUSED, null)
        }
        // It becomes the newest weight once a socket takes it, or it is owed (weightIntentSeq): one
        // an earlier refusal left owed no longer applies then. Until then that one still does.
        val requireDisengaged = !allowWhileEngaged
        if (requireDisengaged && motorBoardLinkLost()) {
            val owedSeq = if (owedIfLinkLost) oweWeightUntilLinkBack(command) else null
            if (owedSeq != null && !handChange) weightLoadSeq.incrementAndGet()
            return WeightSendResult(
                MotorSend.NO_LINK,
                owedSeq,
                notOwedForBoardLink = owedSeq == null,
                command = command,
                limits = limits
            )
        }

        // Optimistic target update, before the send: the dial shows the weight sent (a change on the kiosk's own
        // buttons that no link took while a motor is expected puts it back: sendHandChangeLocked; until a frame
        // settles a send, the next such change goes from it too: lighterOfShownAndSent).
        _telemetryFlow.update {
            it.copy(
                targetWeightLb = command.weightLb,
                profileMode = command.mode,
                modifierPct = command.modifierPct
            )
        }
        noteDialShows(command)
        afterDialShownBeforeSendForTest?.invoke()

        // Sent and recorded under one lock: a refusal (on the link's reader thread) can't be
        // matched in between, however soon it comes back.
        val seq = try {
            synchronized(weightSendLock) {
                val atMs = monotonicNowMs()
                val local = localDaemon.currentSocket()
                val sentOn = local?.takeIf { sendWeightOn(it, viaLocal = true, command, requireDisengaged) }
                    ?: serverWs?.takeIf { canSendMotorViaServer() && sendWeightOn(it, viaLocal = false, command, requireDisengaged) }
                sentOn?.let { noteWeightSent(it, atMs, command, requireDisengaged) }
            }
        } finally {
            // Once the dial moved and the send is recorded (or failed): a +/- tap that read either before this sees
            // it bumped ([stepWeight]); one that reads the bump reads both as they are now. The dial moved: a
            // switched-to lifter's wait for a load ends ([dialLoadSeq]), only once a tap that read the dial before
            // this would see [weightLoadSeq] moved. One its caller then puts back for no link restores the wait
            // ([keepSwitchLoadWaitLocked]).
            if (!handChange) {
                weightLoadSeq.incrementAndGet()
                dialLoadSeq.incrementAndGet()
            }
        }
        // An off-Tonal load just went out: frames from before it still read the old load, so the lowest-weight
        // correction waits its interval before it looks again ([keepOffTonalAtLowestLocked]).
        if (seq != null && offTonalLoad()) offTonalCorrectedAtMs = monotonicNowMs()
        // Said only once a socket took it: a load that went nowhere, or is owed (it may never go out), changed nothing
        // yet. An owed one is said when it is delivered ([deliverOwedWeight], [carryOwedWeight]).
        if (seq != null) noteLoweredLoad(command, limits, handChange)
        return WeightSendResult(carried(seq != null), seq, command = command, limits = limits, dialShown = true)
    }

    /**
     * Whether the overload pill offers [ui]'s hint ([KioskUiState.overloadSuggestion]) against the
     * target [frame] shows: a ready hint whose weight ([OverloadSuggestion.recommendedWeightLb]: the
     * last set's logged weight plus the bump), as [setWeight] sends it in the frame's mode and modifier,
     * is above the frame's target. A "+5" at or below the dial (turned up since that set, or a step's
     * heavier load) is not offered: it would lower the weight, or change nothing. Never on an AUTO
     * routine step for a lifter with Auto-Adjust Weights ON: that already handles progression, and the
     * older +5 lb hint could contradict it (everywhere else, Free Lift and fixed-weight steps,
     * Auto-Adjust doesn't apply). The pill's visibility and its tap ([applyOverloadSuggestion]) both
     * use it. Allocation-free, for the 30 Hz render; lock-free.
     */
    fun overloadPillOffered(ui: KioskUiState = _uiStateFlow.value, frame: TelemetryFrame = _telemetryFlow.value): Boolean {
        val suggestion = ui.overloadSuggestion ?: return false
        if (!suggestion.ready || suggestion.recommendedWeightLb < Units.MIN_WEIGHT_LB) return false
        // Off the Tonal the motor stays at its lowest weight: nothing to raise.
        if (offTonalShown(ui)) return false
        if (ui.autoAdjustWeights && ui.currentStep?.autoWeight == true) return false
        return overloadPillLoadLb(ui, frame, suggestion.recommendedWeightLb) > frame.targetWeightLb
    }

    /**
     * The weight the overload pill sends for [recommendedLb] in [frame]'s mode and modifier: within the lifter's
     * range ([handLimits]; on a bar move no more than the bar's top). A mode that adds load keeps it and has its
     * extra trimmed as it is sent ([Units.clampWeightForDynamicMode], [Units.capModifierPct]).
     */
    private fun overloadPillLoadLb(ui: KioskUiState, frame: TelemetryFrame, recommendedLb: Double): Double =
        Units.clampWeightForDynamicMode(recommendedLb, frame.profileMode, frame.modifierPct, handLimits(ui))

    /**
     * The overload pill's tap: loads the hint shown ([KioskUiState.overloadSuggestion]) in the mode and
     * modifier shown, as the lifter's own weight, but only while the pill offers it
     * ([overloadPillOffered]: it raises the target) and never under load (refused while the weight reads
     * on, and sent with require_disengaged). Checked and sent under [telemetryLock], where frames and
     * step loads change the target, so neither lands between the check and the send.
     * @return [MotorSend.REFUSED] with nothing sent when the pill offers nothing, or a switched-to lifter's weight
     *   is still loading ([heldForSwitchLoadLocked]); otherwise what [setWeight] returns.
     */
    fun applyOverloadSuggestion(): MotorSend = synchronized(telemetryLock) {
        val ui = _uiStateFlow.value
        val suggestion = ui.overloadSuggestion
        if (suggestion == null || !overloadPillOffered(ui)) return@synchronized MotorSend.REFUSED
        // A switched-to lifter's weight still loading: the hint, and the mode shown, may be the previous lifter's.
        if (heldForSwitchLoadLocked()) return@synchronized MotorSend.REFUSED
        // Within the lifter's range as offered ([overloadPillLoadLb]): on a bar move never past the bar's top.
        setWeight(overloadPillLoadLb(ui, _telemetryFlow.value, suggestion.recommendedWeightLb), allowWhileEngaged = false, byLifter = true)
    }

    /**
     * What the lifter was last told of a change of their own whose mode extra was trimmed ([sendHandChangeLocked],
     * [WeightLimits.loweredLoadMessage]), or null since one that wasn't, and the [weightIntentSeq] that change left
     * ([handCapNoticedSeq]): a lifter tapping + at the top is told once, not on every tap, and told again once any
     * other weight went out or was asked for since. Guarded by [telemetryLock].
     */
    private var handCapNoticedMessage: String? = null

    /** See [handCapNoticedMessage]. Guarded by [telemetryLock]. */
    private var handCapNoticedSeq = -1L

    /** What [sendHandChangeLocked] did with the lifter's change. */
    private enum class HandChange {
        /** A link took it. */
        SENT,

        /** No link took it and no motor is expected ([sentUnlessMotorExpected]): the dial shows it, as it always has. */
        SHOWN_UNSENT,

        /** No link took it while a motor is expected: the dial went back, and the lifter was told. */
        PUT_BACK,

        /** Refused (locked, or an experimental mode while they're off): nothing sent or shown. */
        REFUSED
    }

    /**
     * Under [telemetryLock]: sends a change the lifter made on the dial themselves (a +/- tap, the keypad, a
     * mode pill, the modifier buttons): [command], the load picked ([lighterOfShownAndSent]) from [weightLb] (as
     * asked, before the mode's cap), allowed while the weight is on. The load picked goes out, not [weightLb]: a range
     * that grew since the pick doesn't lift it, one that shrank cuts it. No link took it while a motor is expected ([sentUnlessMotorExpected]): the
     * dial goes back to the load it showed, nothing is owed, and the lifter is told the motor can't be reached
     * ([MOTOR_UNREACHABLE_NOT_CHANGED]), as for a coach load ([executeCoachAction]). With no motor expected the
     * dial shows it, as it always has. It counts as the lifter's change ([noteLifterWeightChange]) only once it
     * took effect, and a mode whose extra was trimmed so the peak fits the range's top ([Units.capModifierPct]; the
     * base is never lowered for the mode) is told once ([handCapNoticedMessage]). Sent, and put back, under the lock,
     * so no frame lands in between. On an off-Tonal exercise [command] is the motor's lowest weight in standard
     * ([weightCommandFor], and [setWeightTracked] works it out again): a change that asked for another weight
     * ([weightLb]) or mode ([askedMode], null: the mode wasn't the change) is told so ([OffTonal.MOTOR_STAYS_AT_LOWEST]),
     * as the lifter's other weight changes there are. [carries]: a weight set with +/- or the keypad, which
     * "Keep Weight Changes" carries to the routine's other sets once it took effect ([noteWeightCarryLocked]).
     */
    private fun sendHandChangeLocked(
        weightLb: Double,
        command: WeightCommand,
        limits: WeightLimits = _uiStateFlow.value.weightLimits,
        askedMode: String? = null,
        carries: Boolean = false
    ): HandChange {
        val ui = _uiStateFlow.value
        val intentBefore = weightIntentSeq.get()
        // The dial and asked-% record as they were, put back below, still under the lock, if no link took the change.
        val snapshot = snapshotOptimisticDialLocked()
        val tracked = setWeightTracked(
            command.weightLb,
            command.mode,
            command.modifierPct,
            allowWhileEngaged = true,
            byLifter = false,
            handChange = true,
            maxPeakLb = totalLoadLb(command),
            askedModifierPct = command.askedModifierPct
        )
        return when (sentUnlessMotorExpected(tracked.result)) {
            MotorSend.NO_LINK -> {
                restoreOptimisticDialLocked(snapshot, tracked, keepSwitchWait = false)
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(MOTOR_UNREACHABLE_NOT_CHANGED))
                HandChange.PUT_BACK
            }
            MotorSend.SENT -> {
                noteLifterTookOverLaunchRestore()
                noteLifterWeightChange()
                val sentCommand = tracked.command ?: command
                if (carries) noteWeightCarryLocked(sentCommand.weightLb, tracked.seq)
                // The range the send used, held to the bar's top on a bar move as the pick was ([handLimits]).
                val sentLimits = BarWeight.perArmLimits(tracked.limits ?: limits, ui.activeBarMove)
                // Off the Tonal (setWeightTracked's own notice is for byLifter sends only): only the lowest weight went
                // out (or, with no motor expected, is shown). Not said for a change put back for no link (that says the
                // motor can't be reached) or refused.
                if (offTonalLoad() &&
                    (weightLb != sentCommand.weightLb || (askedMode != null && !askedMode.equals(sentCommand.mode, ignoreCase = true)))
                ) {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(OffTonal.MOTOR_STAYS_AT_LOWEST))
                }
                // The mode's extra trimmed so the peak fits the range's top (the base is the lifter's: never lowered
                // for the mode). Only the trim is said here: the dial's own steps already stop at the range.
                val trimMessage = sentLimits.loweredLoadMessage(
                    weightLb, sentCommand.weightLb, sentCommand.mode, sentCommand.askedModifierPct,
                    sentCommand.modifierPct, ui.activeUnit, includeBase = false, bar = ui.activeBarMove
                )
                if (trimMessage == null) {
                    handCapNoticedMessage = null
                } else {
                    // Not again for a change at the same trim with nothing else sent or asked for since.
                    if (handCapNoticedMessage != trimMessage || handCapNoticedSeq != intentBefore) {
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(trimMessage))
                    }
                    handCapNoticedMessage = trimMessage
                    // With no motor expected nothing went out, and the intent is still the one before.
                    handCapNoticedSeq = tracked.seq ?: intentBefore
                }
                if (tracked.result == MotorSend.SENT) HandChange.SENT else HandChange.SHOWN_UNSENT
            }
            MotorSend.REFUSED -> HandChange.REFUSED
        }
    }

    /**
     * What a change of the lifter's own goes out at, worked out by [change] (the weight before the mode's cap, and
     * the command; null: the change leaves that load as it is) from the load shown ([shown]) and, while it is still
     * the one to go from ([tapBaseLocked]), from the last weight sent ([sent]): the lighter by the motor's peak
     * ([totalLoadLb]), a load left as it is counting as itself. A last send in an experimental mode turned off
     * since is gone from in Standard, as it would go out now ([deliverableCommand]), so a change from it can go
     * lighter than the motor's curve was. A change from the dial that is itself in such a mode is taken as it is,
     * whatever the last send: it is refused, as it always was ([setWeightTracked]). Null if the lighter is a load left as it is:
     * nothing goes out (a modifier button where it changes nothing): the motor keeps the load it has, and the
     * dial shows it once a newer frame does.
     * A frame built before the last weight went out shows the load before it, so changing the load shown alone
     * undoes that weight (two quick -5 taps from 50 lb both sent 45; a mode pill or a modifier button after a tap
     * sent the load before it again); a lighter frame, mode and all, can be another client's pick since that send,
     * never to be changed up from. So what goes out is never heavier than the change from the lighter of the two,
     * and a quick change after a stale lighter frame can go out lighter than meant: worth another tap, never more load.
     */
    private inline fun lighterOfShownAndSent(
        shown: TelemetryFrame,
        sent: WeightCommand?,
        limits: WeightLimits = _uiStateFlow.value.weightLimits,
        change: (WeightCommand) -> Pair<Double, WeightCommand>?
    ): Pair<Double, WeightCommand>? {
        val shownLoad = WeightCommand(shown.targetWeightLb, shown.profileMode, shown.modifierPct, askedPctShown(shown))
        val fromShown = change(shownLoad)
        if (sent == null) return fromShown
        // Read once, for both below.
        val experimentalOn = prefs.experimentalModesEnabled
        // Never over a dial change in an experimental mode turned off since (or a dial in one, left as it is).
        if (Units.isExperimentalMode((fromShown?.second ?: shownLoad).mode) && !experimentalOn) return fromShown
        val base = if (Units.isExperimentalMode(sent.mode) && !experimentalOn) deliverableCommand(sent, experimentalOn, limits) else sent
        val fromSent = change(base)
        val sentTotal = totalLoadLb(fromSent?.second ?: base)
        return if (sentTotal <= totalLoadLb(fromShown?.second ?: shownLoad)) fromSent else fromShown
    }

    /**
     * Bumped as [switchUser] shows another lifter (under [telemetryLock]), and by every weight [setWeightTracked]
     * shows or owes other than a change on the kiosk's +/-, keypad, mode pills or modifier ([sendHandChangeLocked]):
     * a lifter's load (a switch's, a Work-In partner's, a held AUTO step's, also one then put back for no link), a
     * step's or exercise's, a coach load, the launch restore, an owed weight delivered ([deliverOwedWeight]), the
     * overload pill, a phone's, the experimental modes' opt-out. Bumped once the dial moved and the send is recorded, so a +/- tap ([stepWeight]) that read the dial or the last
     * send before it sees the bump: it stepped from another load, and goes out for no one (a load that left the dial
     * as it was drops it too: told to tap again, nothing heavier). Those sent under [telemetryLock] (all but a
     * phone's weight and the experimental modes' opt-out) never land between the tap's check and its send; either
     * of those two can, and the tap then still goes out, before or after it, stepped from the load before it. Not
     * bumped by [resendHeldStepWeightLocked] or [carryOwedWeight], which send and move the dial outside
     * [setWeightTracked]: a tap worked out from the dial before either still goes out after it, as on `main`
     * before [stepWeight] checked this.
     */
    private val weightLoadSeq = AtomicLong(0L)

    /**
     * Bumped, after [weightLoadSeq], by the weights that bump that and move the dial (not one only owed, nor a lifter
     * switch shown): a switched-to lifter's wait for a load ends with it ([switchLoadWait]), unless the load is then
     * put back for no link, which keeps the wait on ([keepSwitchLoadWaitLocked]).
     */
    private val dialLoadSeq = AtomicLong(0L)

    /**
     * A switched-to lifter whose own weight is still on its way ([switchUser]): from when they are shown until
     * a load moved the dial since ([dialLoadSeq]: theirs, or a step's, a coach load, a phone's; not one then put back
     * for no link, [keepSwitchLoadWaitLocked]), the latest switch
     * ended (its load sent, none found, its refresh failed: [endSwitchLoadWait]; a newer switch takes the wait over
     * as it shows the lifter, or ends it as it ends), or [switchLoadWaitMs] passed. Meanwhile the lifter's weight
     * buttons, which all go from the dial (still the previous lifter's load), and the overload pill send nothing
     * ([heldForSwitchLoadLocked]), except while the weight is on: no load can go out then, so the dial is the
     * motor's own load, and any change from it (a "-" under load, or any other button) is made on what the lifter is
     * lifting (a Work-In partner's weight owed meanwhile can still go out once the weight is off: [applyWorkInWeight]).
     * Never WEIGHT OFF or Weight On. Guarded by [telemetryLock].
     */
    private var switchLoadWait: SwitchLoadWait? = null

    private class SwitchLoadWait(val lifterName: String, val untilMs: Long, val dialLoadsAtShow: Long)

    /** See [switchLoadWait]; tests shorten it. */
    @Volatile
    internal var switchLoadWaitMs = SWITCH_LOAD_WAIT_MS

    /**
     * Under [telemetryLock]: whether a switched-to lifter's weight is still loading ([switchLoadWait]) with the weight
     * off; if so the lifter is told to tap again in a moment, and their button sends nothing.
     */
    private fun heldForSwitchLoadLocked(): Boolean {
        if (!switchLoadWaitOnLocked() || isWeightCurrentlyEngaged()) return false
        _effectsFlow.tryEmit(KioskEffect.ShowMessage(switchLoadingMessage(switchLoadWait?.lifterName.orEmpty())))
        return true
    }

    /** Under [telemetryLock]: whether [switchLoadWait] still holds (cleared here once it no longer does). */
    private fun switchLoadWaitOnLocked(): Boolean {
        val wait = switchLoadWait ?: return false
        if (dialLoadSeq.get() != wait.dialLoadsAtShow || monotonicNowMs() >= wait.untilMs) {
            switchLoadWait = null
            return false
        }
        return true
    }

    /**
     * [switchUser]'s switch [seq] is done with its load ([switchLoadWait]): the wait ends if it is still the latest
     * switch. One a newer switch overtook leaves the wait to that one, which takes it over as it shows its lifter
     * (or ends it as it ends), so a second tap on the lifter shown doesn't end it before their weight loads.
     */
    private fun endSwitchLoadWait(seq: Long) = synchronized(telemetryLock) {
        if (switchUserSeq.get() == seq) switchLoadWait = null
    }

    /**
     * Under [telemetryLock], before a load its caller puts back if no link takes it (a coach load, a held AUTO
     * step's, a step's or exercise's: [sendAttachmentAndWeight]): the switched-to lifter's wait for a load, if on,
     * for [keepSwitchLoadWaitLocked].
     */
    private fun switchLoadWaitBeforeLoadLocked(): SwitchLoadWait? = if (switchLoadWaitOnLocked()) switchLoadWait else null

    /**
     * Under [telemetryLock], as a load is put back for no link: the wait [before] it ([switchLoadWaitBeforeLoadLocked])
     * stays on, with its own bound, though the load moved [dialLoadSeq]: the dial is the previous lifter's load
     * again. Not if a newer wait took its place. One cleared since is set again: the caller holds [telemetryLock]
     * from before the load to here, so only the load's own [dialLoadSeq] bump (or the bound, which it keeps) can
     * have cleared it, never a switch's end ([endSwitchLoadWait]) or a newer switch. A phone's weight or the
     * experimental modes' opt-out, which move [dialLoadSeq] outside that lock, can land in between: the wait then
     * stays on too (the buttons wait longer, nothing is sent), and the put-back overwrites that load on the dial.
     */
    private fun keepSwitchLoadWaitLocked(before: SwitchLoadWait?) {
        if (before == null) return
        val now = switchLoadWait
        if (now != null && now !== before) return
        switchLoadWait = SwitchLoadWait(before.lifterName, before.untilMs, dialLoadSeq.get())
    }

    /** Unit tests only: whether a switched-to lifter's weight is still loading ([switchLoadWait]). */
    internal fun switchLoadWaitingForTest(): Boolean = synchronized(telemetryLock) { switchLoadWaitOnLocked() }

    /**
     * The lifter's +/- tap, [deltaDisplay] in the unit shown, allowed while the weight is on: stepped from the
     * load shown and the last weight sent, the lighter going out ([lighterOfShownAndSent]). So quick taps the
     * same way down are exact, and a quick tap after a stale lighter frame can land lighter than tapped, never
     * heavier. Its mode and modifier come from the load it steps from (in Standard from a last send in an
     * experimental mode turned off since, as it would go out now). Worked out from the dial and the last
     * send as tapped, not as sent: if another lifter was shown, or any other weight (a lifter's, a step's, a coach
     * load, the launch restore, the overload pill, a phone's) moved the dial or was owed meanwhile ([weightLoadSeq]), the tap
     * stepped from another load, so nothing goes out, and the lifter is told to tap again ([TAP_WEIGHT_CHANGED];
     * the exceptions are in [weightLoadSeq]).
     * Nothing either while a switched-to lifter's weight is still loading, the weight off ([heldForSwitchLoadLocked]). Sent as
     * [sendHandChangeLocked] sends it.
     */
    fun stepWeight(deltaDisplay: Double) {
        if (_uiStateFlow.value.authRequired) return
        // Before the unit and the dial: a lifter switch or a load that moves either after this read moves this too
        // (a range change doesn't, and needn't: the send clamps to the range as it is then).
        val loadsAtTap = weightLoadSeq.get()
        val ui = _uiStateFlow.value
        val (sent, tappedOn) = tapBaseAndDial()
        // The step before the mode's cap ([nextLb]) and what goes out ([command]).
        // Both loads are per cable. On a bar move ([KioskUiState.activeBarMove]) the tap moves the bar total shown,
        // so each cable moves half of it ([BarWeight.stepPerArm]): +5 on the bar is +2.5 per cable.
        val bar = ui.activeBarMove
        val limits = handLimits(ui)
        val (nextLb, command) = lighterOfShownAndSent(tappedOn, sent, limits) { base ->
            val lb = BarWeight.stepPerArm(base.weightLb, deltaDisplay, ui.activeUnit, bar, ui.weightLimits)
            // From the % asked, not the one a trim made of it: a lighter base gets more of the mode's extra back,
            // as Tonal's own app does (DECISIONS section 14).
            lb to weightCommandFor(lb, base.mode, base.askedModifierPct, limits)
        } ?: return
        afterTapReadForTest?.invoke()
        synchronized(telemetryLock) {
            if (heldForSwitchLoadLocked()) return
            if (weightLoadSeq.get() != loadsAtTap) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(TAP_WEIGHT_CHANGED))
                return
            }
            sendHandChangeLocked(nextLb, command, limits, askedMode = tappedOn.profileMode, carries = true)
        }
    }

    /**
     * The keypad's weight, [weightLb], as the lifter's own change, in the mode and modifier of the load shown or of
     * the last one sent (in Standard from a send in an experimental mode turned off since), the lighter
     * ([lighterOfShownAndSent]): sent as [sendHandChangeLocked] sends it (put back
     * and told if no link took it while a motor is expected). Allowed while the weight is on, as it always was.
     * Not while a switched-to lifter's weight is still loading, the weight off ([heldForSwitchLoadLocked]): its mode
     * and modifier would be the previous lifter's. Nothing either if it was typed for a lifter no longer shown
     * ([forLifterId]: the keypad's unit was theirs, and so was the load it was typed against): the lifter is told
     * ([KEYPAD_LIFTER_CHANGED]), under load too, never WEIGHT OFF. Checked under [telemetryLock], where a switch
     * ([switchUser], a session start, the server's session state) shows the next lifter, so one of those lands before
     * the check or after the send. A lifter the engine changes outside that lock (a Work-In rotation as a set logs, a
     * deleted lifter's fallback) can still land between the two, as it can for a +/- tap.
     * @param forLifterId the lifter shown as the weight was typed (the keypad's, as it opened); by default the one
     *   shown as this is called (read before the lock: a switch in between is refused, nothing sent).
     * @param typedAsBarTotal whether the keypad showed the move as a Smart Bar move as it opened ([BarWeight]): then
     *   [weightLb] is half the bar total typed. Nothing is sent if the move is not (or no longer not) one now
     *   ([KEYPAD_MOVE_CHANGED]). By default the move shown as this is called.
     * @return false only when the switch wait held it: nothing sent, the lifter told to set it again in a moment (the
     *   keypad stays open on a number they typed). True otherwise, whatever came of it, as the keypad always closed.
     */
    fun enterWeight(
        weightLb: Double,
        forLifterId: String? = _uiStateFlow.value.activeUser?.id,
        typedAsBarTotal: Boolean = _uiStateFlow.value.activeBarMove
    ): Boolean {
        if (_uiStateFlow.value.authRequired) return true
        synchronized(telemetryLock) {
            // Under the lock, where a switch shows the next lifter (exceptions: the KDoc).
            if (_uiStateFlow.value.activeUser?.id != forLifterId) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(KEYPAD_LIFTER_CHANGED))
                return true
            }
            // Typed as a bar total and the move is no longer a bar move, or the other way: [weightLb] would load
            // twice or half what the lifter meant. Nothing sent, under load too.
            if (_uiStateFlow.value.activeBarMove != typedAsBarTotal) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(KEYPAD_MOVE_CHANGED))
                return true
            }
            if (heldForSwitchLoadLocked()) return false
            // On a bar move (checked equal to [typedAsBarTotal] above) held to the bar's top, a mode's peak included.
            val limits = handLimits()
            val sent = synchronized(weightSendLock) { tapBaseLocked() }
            val picked = lighterOfShownAndSent(_telemetryFlow.value, sent, limits) { base ->
                val cmd = weightCommandFor(weightLb, base.mode, base.askedModifierPct, limits)
                // The load in effect, untrimmed: nothing to send. A trimmed one still goes, so its notice runs. Off the
                // Tonal another weight typed still goes (as the lowest weight again), so the lifter is told why the dial
                // stays there ([sendHandChangeLocked]).
                val offTonalAskedOther = offTonalLoad() && weightLb != cmd.weightLb
                if (cmd.isSameLoadAs(base) && cmd.modifierPct >= cmd.askedModifierPct && !offTonalAskedOther) null
                else weightLb to cmd
            } ?: return true
            sendHandChangeLocked(picked.first, picked.second, limits, carries = true)
        }
        return true
    }

    /**
     * Under [telemetryLock]: a weight the lifter set on the dial (+/- or the keypad) took effect as [weightLb], the
     * weight that went out, sent as [seq] (null: shown with no motor expected). With their "Keep Weight Changes" on,
     * the routine's other sets planned as the one shown load it too ([WeightCarry]), unless that send is refused after
     * all ([takeUnflaggedWeightRefusal]). Not on an off-Tonal move (only the lowest weight went out).
     */
    private fun noteWeightCarryLocked(weightLb: Double, seq: Long?) {
        val ui = _uiStateFlow.value
        val uid = ui.activeUser?.id ?: return
        val step = ui.currentStep ?: return
        if (!prefs.isKeepWeightChanges(uid) || !carriesWeight(uid, step) || offTonalLoad()) return
        weightCarry.note(ui.routineSteps, uid, step, weightLb, seq)
    }

    /**
     * Whether [step] loads its planned weight for [userId], so a change by hand can stand in for it. A program step,
     * or an AUTO step with Auto-Adjust ON (or not read yet), loads the lifter's own remembered weight instead.
     */
    private fun carriesWeight(userId: String, step: RoutineStep): Boolean =
        step.programLoadPct == null && (!step.autoWeight || autoAdjustKnownOrNull(userId) == false)

    /** Under [telemetryLock]: the weight "Keep Weight Changes" loads on [step] for [userId], or null: its own. */
    private fun carriedWeightLocked(userId: String, step: RoutineStep): Double? =
        if (prefs.isKeepWeightChanges(userId) && carriesWeight(userId, step)) weightCarry.weightFor(userId, step) else null

    /** Unit tests only: runs in [stepWeight] once the tap's step is worked out, before it takes [telemetryLock]. */
    @Volatile
    internal var afterTapReadForTest: (() -> Unit)? = null

    /** Unit tests only: the daemon's weight range, as its health would report it. */
    internal fun setWeightLimitsForTest(limits: WeightLimits) = _uiStateFlow.update { it.copy(weightLimits = limits) }

    /**
     * [c]'s peak load, its weight with what its mode adds on top, as the motor works it out ([Units.motorPeakLb]):
     * two loads the half-pound display shows as equal can differ there.
     */
    private fun totalLoadLb(c: WeightCommand): Double = Units.motorPeakLb(c.weightLb, c.mode, c.modifierPct)

    /**
     * The per-cable range the lifter's own weight buttons (+/-, keypad, mode pills, modifier, overload pill) work in on
     * the move [ui] shows: the daemon's, which on a Smart Bar move is the bar's too ([BarWeight.perArmLimits]: twice
     * the model's per-cable top on the bar), so no button there sends a load (a mode's peak included) past it.
     */
    private fun handLimits(ui: KioskUiState = _uiStateFlow.value): WeightLimits =
        BarWeight.perArmLimits(ui.weightLimits, ui.activeBarMove)

    /**
     * [tapBaseLocked] and the dial for a tap, read without waiting on [telemetryLock]: the tap is worked out as the
     * lifter tapped, so a load sent under that lock (a launch restore) still goes out first. The send is read again
     * after the dial, and both are read again if it changed or any send went out in between ([weightIntentSeq]),
     * even one already settled. So a frame that settled the send after moving the dial gives the new dial with no
     * send. One still settling it when the send is read again, or a load recorded as
     * sent only after it moved the dial ([setWeight] outside the lock), pairs the new dial with the older send:
     * the tap takes the lighter of the two, never heavier than either. After [TAP_SNAPSHOT_TRIES] the last send
     * read goes with a dial read after it, which pairs the same way. A load [setWeightTracked] shows or owes under
     * [telemetryLock] after the tap's [weightLoadSeq] read (a launch restore) drops the tap, checked by [stepWeight];
     * the exceptions are in [weightLoadSeq].
     */
    private fun tapBaseAndDial(): Pair<WeightCommand?, TelemetryFrame> {
        var seq: Long
        var sent: WeightCommand?
        synchronized(weightSendLock) { seq = weightIntentSeq.get(); sent = tapBaseLocked() }
        repeat(TAP_SNAPSHOT_TRIES) {
            val dial = _telemetryFlow.value
            val seqAgain: Long
            val again: WeightCommand?
            synchronized(weightSendLock) { seqAgain = weightIntentSeq.get(); again = tapBaseLocked() }
            // The same recorded send still unsettled (each send is a new intent, with its own command), or none
            // either time with nothing sent in between.
            if (seqAgain == seq && again === sent) return sent to dial
            seq = seqAgain
            sent = again
        }
        return sent to _telemetryFlow.value
    }

    /**
     * Under [weightSendLock]: the load a change of the lifter's own also goes from ([lighterOfShownAndSent]): the
     * last `set_weight` that went out ([lastWeightSend]) while it is still the newest weight asked for
     * ([weightIntentSeq]: no step change, owed weight, Finish or other intent since), went out on a link that can
     * still carry motor commands (one that dropped since may never have carried it), and nothing has settled
     * it since ([lastWeightSendSettled]: a live frame late enough, or a server one since that
     * daemon link changed, [settleTapBase]). Null otherwise: the change goes from the load shown alone.
     * A refusal the kiosk matched to it ([takeUnflaggedWeightRefusal], [oweRefusedWeight]) clears
     * [lastWeightSend] too.
     */
    /**
     * The last [ASKED_LOADS_KEPT] distinct loads the dial was set to show, newest first, each with the modifier asked
     * for it before a trim ([WeightCommand.askedModifierPct]), for [askedPctShown]. More than one: a send put back or
     * refused, or frames built before the newer sends, still show an older one.
     */
    @Volatile
    private var askedLoadsShown: List<WeightCommand> = emptyList()
    private var askedLoadsSeq: Long = 0L

    private class OptimisticDialSnapshot(
        val telemetry: TelemetryFrame,
        val wait: SwitchLoadWait?,
        val askedLoads: List<WeightCommand>,
        val askedSeq: Long
    )

    /**
     * Notes that the dial now shows [c] (or the motor already has it): every path that moves the dial or accepts a load
     * as the motor's own ([setWeightTracked], [carryOwedWeight], [resendHeldStepWeightLocked], a step load already on
     * the motor) calls it, so a later weight change starts from the % asked for it.
     */
    private fun noteDialShows(c: WeightCommand) {
        // Its own lock (callers hold different ones, or none): two at once don't drop either.
        synchronized(askedLoadsLock) {
            askedLoadsSeq++
            askedLoadsShown = (listOf(c) + askedLoadsShown.filterNot { it.isSameLoadAs(c) }).take(ASKED_LOADS_KEPT)
        }
    }

    /** Guards [askedLoadsShown] and [askedLoadsSeq]'s read-modify-write ([noteDialShows]); innermost, never held while taking another. */
    private val askedLoadsLock = Any()

    /** Under [telemetryLock]: captures the dial, switch-load wait, and asked-% record before an optimistic send. */
    private fun snapshotOptimisticDialLocked(): OptimisticDialSnapshot {
        val (askedLoads, askedSeq) = synchronized(askedLoadsLock) { askedLoadsShown to askedLoadsSeq }
        return OptimisticDialSnapshot(
            telemetry = _telemetryFlow.value,
            wait = switchLoadWaitBeforeLoadLocked(),
            askedLoads = askedLoads,
            askedSeq = askedSeq
        )
    }

    /**
     * Under [telemetryLock]: puts back the dial, and restores the asked-% record from [snapshot] if [tracked]
     * wrote its own command to it and nothing newer was recorded since (so a concurrent update is never overwritten).
     */
    private fun restoreOptimisticDialLocked(
        snapshot: OptimisticDialSnapshot,
        tracked: WeightSendResult,
        keepSwitchWait: Boolean = true
    ) {
        _telemetryFlow.update {
            it.copy(
                targetWeightLb = snapshot.telemetry.targetWeightLb,
                profileMode = snapshot.telemetry.profileMode,
                modifierPct = snapshot.telemetry.modifierPct
            )
        }
        val shownCommand = tracked.command
        if (tracked.dialShown && shownCommand != null) {
            synchronized(askedLoadsLock) {
                if (askedLoadsSeq == snapshot.askedSeq + 1L && askedLoadsShown.firstOrNull() === shownCommand) {
                    askedLoadsShown = snapshot.askedLoads
                }
            }
        }
        if (keepSwitchWait) keepSwitchLoadWaitLocked(snapshot.wait)
    }

    /**
     * The modifier asked for with the load [frame] shows: what was asked when the dial was set to it and its % was
     * trimmed to fit the range's top ([Units.capModifierPct]), else the frame's own. A weight change of the lifter's
     * own goes from it, so a lighter base gets the mode's extra back (Tonal's own rule); a logged set or a remembered
     * lift keeps the frame's (what was lifted).
     */
    private fun askedPctShown(frame: TelemetryFrame): Int =
        askedLoadsShown.firstOrNull { it.isShownBy(frame) }?.askedModifierPct ?: frame.modifierPct

    private fun tapBaseLocked(): WeightCommand? {
        val sent = lastWeightSend ?: return null
        if (lastWeightSendSettled || sent.seq != weightIntentSeq.get()) return null
        val onCurrentLink = sent.via === localDaemon.currentSocket() || (sent.via === serverWs && canSendMotorViaServer())
        return sent.command.takeIf { onCurrentLink }
    }

    /**
     * How long after a `set_weight` went out a frame that came in can still have been built before the
     * daemon had it, for [settleTapBase]: [WEIGHT_SHOWN_AFTER_SEND_MS]; unit tests change it rather than
     * wait out, or race, the real one.
     */
    @Volatile
    internal var tapBaseSettleMs = WEIGHT_SHOWN_AFTER_SEND_MS

    /**
     * The server socket [via]'s daemon link changed ([WsInboundMessage.DaemonStatus]): a weight sent on it before
     * is settled for [tapBaseLocked] by the next live server frame while that socket is current, relayed after
     * the change ([settleTapBaseOnNextFrame], [settleTapBase]), however soon, not by the status itself (a late
     * enough frame still settles it too). Still matched to a refusal. Takes [weightSendLock].
     */
    private fun retireTapBaseFrom(via: WebSocket?) {
        if (via == null) return
        synchronized(weightSendLock) {
            if (lastWeightSend?.via === via) settleTapBaseOnNextFrame = true
        }
    }

    /**
     * Called by [handleTelemetryFrame], under [telemetryLock], for a live frame already made the current
     * one, on any link, that came in at [arrivedAtMs] (read before the locks): settles [lastWeightSend]
     * for [tapBaseLocked] once that is [tapBaseSettleMs] or more after it went out, so the frame was built
     * after the daemon had it (as [retireShownWeightSend] reasons): what it shows (another client's pick
     * since, or a load the daemon kept) is the motor's. Not on a frame merely showing the send's load:
     * one built before an earlier send can show the same load (50, then 55, then 50 lb), with the motor
     * still to take that 55. A frame relayed slower than that only loses a tap's step from the send: the
     * tap then steps from the load shown alone. Also, however soon, the first live frame whose [source] is the
     * server, while the send's socket is still the current one, since that socket's daemon link changed
     * ([settleTapBaseOnNextFrame]): the server relays it after the change, in order, on the same reader thread.
     * Not one from the local link, which isn't ordered with it. (A late frame still coming in on a server socket
     * already replaced would count too; it is shown on the dial as it is, as on `main`.) Takes [weightSendLock];
     * allocation-free, for the 30 Hz path.
     */
    private fun settleTapBase(arrivedAtMs: Long, source: TelemetrySource) {
        synchronized(weightSendLock) {
            val sent = lastWeightSend ?: return
            val afterLinkChange = settleTapBaseOnNextFrame && source == TelemetrySource.SERVER && sent.via === serverWs
            if (!lastWeightSendSettled && (afterLinkChange || arrivedAtMs - sent.atMs >= tapBaseSettleMs)) {
                lastWeightSendSettled = true
            }
        }
    }

    /**
     * The asked weight and the command the lifter was last told went out lighter ([noteLoweredLoad]), or null since
     * one that wasn't lowered: a step or a remembered weight loading again at the same cap isn't said again.
     */
    @Volatile
    private var loweredLoadNoticed: Triple<Double, Double, String>? = null

    /**
     * Tells the lifter, once, when a load that isn't their own dial change goes out lighter than [askedLb] because of
     * [limits] ([WeightLimits.loweredLoadMessage]: over the machine's per-cable limit, or a mode's extra load): a
     * step, a remembered weight, a template, a coach or remote weight. Called once a socket took it (an owed one: once delivered).
     * The lifter's own dial changes ([handChange]) say it themselves ([sendHandChangeLocked]); they only end the
     * "already told", as any other weight that went out does, so the next lowered load is said again. The weight asked
     * is [WeightCommand.askedWeightLb] (a command worked out before carries it, e.g. a Work-In partner's 170 lb).
     */
    private fun noteLoweredLoad(command: WeightCommand, limits: WeightLimits, handChange: Boolean) {
        val askedLb = command.askedWeightLb
        if (handChange) {
            loweredLoadNoticed = null
            return
        }
        // Against the top that lowered it: one sized under 100 lb and delivered after the range rose to 125 says 100.
        // In bar totals on a Smart Bar move, as the dial shows the load there: the move the command loads (a step
        // change's load goes out before its move is shown), else the move shown.
        val ui = _uiStateFlow.value
        val message = limits.explainingLowering(command.sizedUnderMaxLb).loweredLoadMessage(
            askedLb, command.weightLb, command.mode, command.askedModifierPct, command.modifierPct,
            ui.activeUnit, bar = command.barMove ?: ui.activeBarMove
        )
        if (message == null) {
            loweredLoadNoticed = null
            return
        }
        val key = Triple(askedLb, command.weightLb, "${command.mode}/${command.askedModifierPct}/${command.modifierPct}")
        if (loweredLoadNoticed == key) return
        loweredLoadNoticed = key
        _effectsFlow.tryEmit(KioskEffect.ShowMessage(message))
    }

    private val experimentalStateLock = Any()

    fun setExperimentalModesEnabled(enabled: Boolean): Boolean {
        if (_uiStateFlow.value.authRequired) return false
        synchronized(experimentalStateLock) {
            val wasEnabled = prefs.experimentalModesEnabled
            prefs.experimentalModesEnabled = enabled
            _uiStateFlow.update { it.copy(experimentalModesEnabled = enabled) }
            if (enabled || wasEnabled) {
                setExperimentalSyncPending(true)
            }
        }
        emitRawLocalBroadcast(
            SwonalJson.encodeToString(
                buildJsonObject {
                    put("type", "experimental_modes_updated")
                    put("enabled", enabled)
                }
            )
        )
        scope.launch {
            syncExperimentalModesToDaemon(reportFailure = true)
        }
        return true
    }

    private suspend fun syncExperimentalModesToDaemon(reportFailure: Boolean) {
        experimentalSyncMutex.withLock {
            while (true) {
                val desired = synchronized(experimentalStateLock) { prefs.experimentalModesEnabled }
                when (localDaemon.setExperimentalModesDirectWithResult(desired)) {
                    LocalDaemonFailSafeClient.ExperimentalModesSyncResult.UNSUPPORTED_DAEMON -> {
                        _uiStateFlow.update { it.copy(daemonExperimentalModesUnsupported = true) }
                        if (reportFailure) {
                            _effectsFlow.tryEmit(
                                KioskEffect.ShowMessage(
                                    "Your motor daemon (tonal-daemon) is older than Swonal Kiosk and doesn't support experimental resistance modes yet. Run an App Update or ./scripts/install-device.sh --sync."
                                )
                            )
                        }
                        return
                    }
                    LocalDaemonFailSafeClient.ExperimentalModesSyncResult.FAILED -> {
                        synchronized(experimentalStateLock) { setExperimentalSyncPending(true) }
                        if (reportFailure) {
                            _effectsFlow.tryEmit(
                                KioskEffect.ShowMessage(
                                    "Could not sync experimental modes to motor daemon; will retry on reconnect."
                                )
                            )
                        }
                        return
                    }
                    LocalDaemonFailSafeClient.ExperimentalModesSyncResult.SYNCED -> {
                        _uiStateFlow.update { it.copy(daemonExperimentalModesUnsupported = false) }
                    }
                }
                if (!desired) {
                    val current = _telemetryFlow.value
                    if (Units.isExperimentalMode(current.profileMode) && !isWeightCurrentlyEngaged()) {
                        setWeight(current.targetWeightLb, "standard", 0, allowWhileEngaged = false)
                    }
                }
                // Re-check atomically under experimentalStateLock so a newer opt-out cannot be cleared
                val done = synchronized(experimentalStateLock) {
                    if (prefs.experimentalModesEnabled == desired) {
                        setExperimentalSyncPending(false)
                        true
                    } else {
                        false
                    }
                }
                if (done) return
            }
        }
    }

    /**
     * A mode pill tap ([mode] is the pill's own mode): sends the mode [ModePills.next] makes of the
     * one shown (as the lifter sees it), at the weight shown, or the last one sent if lighter ([lighterOfShownAndSent]), as the
     * lifter's other buttons send ([sendHandChangeLocked]: allowed while engaged, put back if no link took it
     * while a motor is expected). A weight
     * pill keeps the assist, an assist pill turns it on or off. Combining is available while the
     * daemon says it runs combined modes ([KioskUiState.compositeModesSupported]) or one is shown
     * (normally one the daemon took). Where it isn't (or an experimental mode is shown), every pill
     * gives its own mode alone, exactly as before combined modes (Standard turns Spotter off), and a
     * pick that would have combined reads `/health` again. Nothing is sent for an experimental mode
     * while they're off.
     */
    fun setDynamicMode(mode: String) {
        changeMode(mode, toggle = true)
    }

    /**
     * Turns [assist] (Spotter or Burnout; anything else is ignored) on with the weight mode shown,
     * replacing the other assist, and never turns it off: VBT "Enable Spotter". Sends nothing when that
     * assist is on already, unless no link carried the pick that shows it and no frame has replaced it since.
     * Where it can't combine (see [setDynamicMode]) it is the assist alone, as
     * before combined modes.
     */
    fun setAssist(assist: String) {
        if (assist.lowercase(Locale.US) in ModeCombos.ASSISTS) changeMode(assist, toggle = false)
    }

    /**
     * The mode a pick (a pill or [setAssist]) last showed without any link carrying it ([MotorSend.NO_LINK]):
     * shown, but never sent. A repeat [setAssist] of that mode sends it again instead of taking it as on already.
     * A pick a link carried clears it, and so does any telemetry frame (the daemon's own mode is shown then); a
     * refused pick, which shows nothing, leaves it. Other weight sends don't touch it: at worst one more send of
     * the mode shown, as every tap was before combined modes. A pick put back (no link took it while a motor is
     * expected: [sendHandChangeLocked]) leaves it too: the mode before it is shown again. Guarded by [telemetryLock].
     */
    private var modeShownUnsent: String? = null

    private fun changeMode(mode: String, toggle: Boolean) {
        if (_uiStateFlow.value.authRequired) return
        val norm = mode.lowercase(Locale.US)
        if (Units.isExperimentalMode(norm) && !prefs.experimentalModesEnabled) {
            _effectsFlow.tryEmit(
                KioskEffect.ShowMessage("Experimental resistance modes are disabled. Opt in under Admin & System settings.")
            )
            return
        }
        // Serialized with telemetry frame publication/clearing under [telemetryLock] so an older frame
        // cannot clear a newer NO_LINK pick's [modeShownUnsent] marker while the optimistic mode is shown.
        var shouldRefreshHealth = false
        synchronized(telemetryLock) {
            if (_uiStateFlow.value.authRequired) return@synchronized
            // A switched-to lifter's weight still loading (the weight off): a pick would go from the previous lifter's load.
            if (heldForSwitchLoadLocked()) return@synchronized
            val current = _telemetryFlow.value
            val shown = current.profileMode.lowercase(Locale.US)
            val combined = ModePills.next(shown, norm, toggle)
            // A combined mode shown (normally one the daemon took, though its /health didn't say so; for a frame, one
            // just sent and not yet answered) lets the picks combine too.
            val canCombine = _uiStateFlow.value.compositeModesSupported || ModeCombos.isComposite(shown)
            // Can't combine (not confirmed, or an experimental mode shown): the picked mode alone, exactly as on main.
            val next = if (canCombine && combined != null) combined else norm
            // setAssist with that assist on already: nothing to change, unless no link carried the pick that shows it.
            if (!toggle && next == shown && shown != modeShownUnsent) return@synchronized
            // Not confirmed (perhaps a read failed just after a restart): read /health again so a later pick can combine.
            if (!canCombine && combined != null && ModeCombos.isComposite(combined)) shouldRefreshHealth = true
            val targetPct = if (canCombine && combined != null) {
                ModePills.modifierPct(shown, current.modifierPct, next, norm)
            } else {
                ModePills.alonePct(shown, current.modifierPct, next)
            }
            // The pick is the mode shown changed, as the lifter sees it; its weight is the lighter of the one shown and
            // the last one sent ([lighterOfShownAndSent]): a frame built before a +/- tap went out mustn't send the
            // weight before it again.
            val sent = synchronized(weightSendLock) { tapBaseLocked() }
            val limits = handLimits()
            val picked = lighterOfShownAndSent(current, sent, limits) { base ->
                base.weightLb to weightCommandFor(base.weightLb, next, targetPct, limits)
            } ?: return@synchronized
            when (sendHandChangeLocked(picked.first, picked.second, limits, askedMode = next)) {
                HandChange.SHOWN_UNSENT -> modeShownUnsent = next
                HandChange.SENT -> modeShownUnsent = null
                // Put back: the mode shown is the one before the pick, as is the marker.
                HandChange.PUT_BACK, HandChange.REFUSED -> Unit
            }
        }
        if (shouldRefreshHealth) scope.launch { refreshDaemonHealth() }
    }

    /**
     * The modifier's -/+ buttons: [deltaPct] on the modifier, as the lifter's own change ([sendModifierLocked]).
     * Nothing from a load at the end of the mode's range, or in a mode without one.
     */
    fun stepModifierPct(deltaPct: Int) {
        if (_uiStateFlow.value.authRequired || deltaPct == 0) return
        synchronized(telemetryLock) {
            sendModifierLocked { mode, pct ->
                val bounded = Units.clampModifierPctForMode(mode, pct + deltaPct)
                bounded.takeUnless {
                    it == pct || (deltaPct < 0 && it > pct) || (deltaPct > 0 && it < pct)
                }
            }
        }
    }

    /** The modifier set to [pct], as the lifter's own change ([sendModifierLocked]). */
    fun setModifierPct(pct: Int) {
        if (_uiStateFlow.value.authRequired) return
        synchronized(telemetryLock) {
            sendModifierLocked { mode, _ -> Units.clampModifierPctForMode(mode, pct) }
        }
    }

    /**
     * Under [telemetryLock]: the modifier [newPct] makes of a load's (null: none, from that load), in its mode and at
     * its weight, worked out from the load shown and from the last one sent, the lighter going out
     * ([lighterOfShownAndSent]), as [sendHandChangeLocked] sends it. Nothing in a mode without a modifier.
     */
    private inline fun sendModifierLocked(newPct: (mode: String, pct: Int) -> Int?) {
        if (heldForSwitchLoadLocked()) return
        val sent = synchronized(weightSendLock) { tapBaseLocked() }
        val limits = handLimits()
        val picked = lighterOfShownAndSent(_telemetryFlow.value, sent, limits) { base ->
            val mode = base.mode.lowercase(Locale.US)
            if (!Units.modeSupportsModifier(mode)) return@lighterOfShownAndSent null
            val pct = newPct(mode, base.modifierPct) ?: return@lighterOfShownAndSent null
            base.weightLb to weightCommandFor(base.weightLb, mode, pct, limits)
        } ?: return
        sendHandChangeLocked(picked.first, picked.second, limits, askedMode = _telemetryFlow.value.profileMode)
    }

    /**
     * Tells the motor which attachment to use.
     *
     * @param allowWhileEngaged false for a step, exercise or workout change (and the attachment
     *   owed after one, see [resendPendingAttachment]): refused if the weight reads on by now (never
     *   switch the attachment under load), like [setWeight]. Otherwise it goes out at once, on the
     *   accessory gate's route and ahead of anything the gate holds
     *   ([MotorAccessoryGate.sendWithChange]), with require_disengaged: the daemon refuses it too if
     *   the weight is engaged by the time it runs ([handleLoadRefusal]). While the daemon reports
     *   its motor board link down it isn't sent ([MotorSend.NO_LINK]: it would be refused). The
     *   caller decides what a send no link carried means (it holds the step back, see
     *   [sendAttachmentAndWeight]).
     *   Left true (the default) only by a lifter's own pick (an attachment pill, or a set_accessory
     *   command from the embedded server without require_disengaged; with it, see
     *   [setAccessoryUnlessLoaded]), which replaces any attachment still owed for the
     *   exercise shown ([pendingAttachmentResend]) and is the one a later reconnect owes for it
     *   ([lifterAttachmentPick]). It replaces any change the gate still holds and goes out at once
     *   if telemetry confirms resistance is off ([MotorAccessoryGate.sendNow]); a different
     *   attachment picked while resistance may be on turns the weight off first (as the daemon
     *   itself would), and goes out once telemetry shows it off.
     * @return whether it was sent, refused or reached no link, like [setWeight]. A pick the gate
     *   holds (no link took it yet, or the weight isn't confirmed off) is [MotorSend.NO_LINK].
     */
    fun setAccessory(accessory: String, allowWhileEngaged: Boolean = true): MotorSend {
        beforeSetAccessoryForTest?.invoke()
        if (_uiStateFlow.value.authRequired) return MotorSend.REFUSED
        if (!allowWhileEngaged) {
            if (loadBlockedNow()) return MotorSend.REFUSED
            if (motorBoardLinkLost()) return MotorSend.NO_LINK
            return if (motorAccessoryGate.sendWithChange(accessory) != null) MotorSend.SENT else MotorSend.NO_LINK
        }
        return pickAccessory(accessory)
    }

    /**
     * Another client's attachment pick that asked not to change anything under load (an embedded
     * server set_accessory with require_disengaged): refused ([MotorSend.REFUSED]) while locked or
     * while the weight may be on ([loadBlockedNow]), and it never turns the weight off: a remote
     * client never cuts the weight for a switch. Otherwise it is taken as the lifter's own pick
     * (hydration, [lifterAttachmentPick], declared before it is sent), but it goes out only at once
     * and with require_disengaged ([MotorAccessoryGate.sendNowIfAllowed]), so the daemon refuses it
     * too if the weight came on before it runs. If the gate can't send it right now (telemetry
     * doesn't confirm the weight off, the board link is down, a refusal backoff, or no link took
     * it), it is refused and nothing changes (checked before it is declared, so no declaration goes
     * out for it either): the gate never holds it, since a held pick would go
     * out later without the flag ([MotorAccessoryGate.flush]), and the daemon would turn the weight
     * off for it after a Smart Handle press.
     */
    fun setAccessoryUnlessLoaded(accessory: String): MotorSend {
        beforeSetAccessoryForTest?.invoke()
        if (_uiStateFlow.value.authRequired || loadBlockedNow()) return MotorSend.REFUSED
        synchronized(telemetryLock) {
            if (!sendCompanionPickLocked(accessory)) return MotorSend.REFUSED
            // The lifter's own pick from a Companion, so the launch restore no longer applies to it.
            noteLifterTookOverLaunchRestore()
            // Newer than the attachment a Companion's step load still owes, which no longer goes out.
            dropRemoteStepAttachmentLocked()
        }
        return MotorSend.SENT
    }

    /** Unit tests only: true makes a Companion pick's send find no link, after it is declared ([sendCompanionPickLocked]). */
    @Volatile
    internal var companionPickFindsNoLinkForTest: ((accessory: String) -> Boolean)? = null

    /**
     * Under [telemetryLock]: [setAccessoryUnlessLoaded]'s send, also used for the attachment of a
     * Companion's step load ([applyRemoteStepLoad], [deliverOwedRemoteAttachment]). False if the gate
     * can't send it right now, and then nothing changed.
     */
    private fun sendCompanionPickLocked(accessory: String): Boolean {
        // The gate's own check, first: a pick it would refuse is never declared (and undeclared).
        if (!automaticLoadAllowed(monotonicNowMs())) return false
        val priorDeclaration = localDaemon.accessoryDeclaration().second
        // Declaring a step load's own owed attachment forgets what it puts back if dropped: kept for a failed send.
        val step = remoteStepLoad
        val stepDeclarationBefore = step?.declarationBefore
        // What is shown once it goes out: declared before it is sent, like a step's. Restored if
        // the gate still refuses it (its check expired since, or no link took it).
        declareAccessory(accessory)
        if (companionPickFindsNoLinkForTest?.invoke(accessory) == true || !motorAccessoryGate.sendNowIfAllowed(accessory)) {
            declareAccessory(priorDeclaration)
            if (step != null && step === remoteStepLoad) step.declarationBefore = stepDeclarationBefore
            return false
        }
        // A hand pick does the first-hydration send's job, so that send can't override it later.
        motorAccessoryHydrated.set(true)
        pendingAttachmentResend = null
        lifterAttachmentPick = _uiStateFlow.value.activeExercise?.let { PendingAttachment(it.id, accessory) }
        return true
    }

    /**
     * The lifter's own pick ([setAccessory] with `allowWhileEngaged`): a different attachment
     * picked while resistance may be on turns the weight off first.
     */
    private fun pickAccessory(accessory: String): MotorSend {
        // A hand pick does the first-hydration send's job, so that send can't override it later.
        motorAccessoryHydrated.set(true)
        noteLifterTookOverLaunchRestore()
        synchronized(telemetryLock) {
            pendingAttachmentResend = null
            lifterAttachmentPick = _uiStateFlow.value.activeExercise?.let { PendingAttachment(it.id, accessory) }
            // The pick is what is shown now: declared before it is sent, like a step's.
            declareAccessory(accessory)
            // The lifter's own pick wins over the attachment a Companion's step load still owes.
            dropRemoteStepAttachmentLocked()
        }
        // Compared with what the motor reports: a pick of the attachment it already has changes nothing.
        val current = localDaemon.lastLocalTelemetry.value?.accessory ?: _telemetryFlow.value.accessory
        if (!weightOffConfirmed(monotonicNowMs()) && !accessory.equals(current, ignoreCase = true)) {
            disableWeight()
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Weight off to change attachments. ${accessory.lowercase(Locale.US).replace('_', ' ')} is set once it's released."))
        }
        return if (motorAccessoryGate.sendNow(accessory)) MotorSend.SENT else MotorSend.NO_LINK
    }

    /** Unit tests only: runs as [setAccessory] is called, before it checks the weight. */
    @Volatile
    internal var beforeSetAccessoryForTest: (() -> Unit)? = null

    /** Unit tests only: runs as [setWeight] is called, before it checks the weight. */
    @Volatile
    internal var beforeSetWeightForTest: (() -> Unit)? = null

    /**
     * Sends a step's or exercise's [accessory] (none if null) and then its weight ([sendWeight]),
     * each refused if the weight reads on by then (`allowWhileEngaged = false`); returns
     * [MotorSend.SENT], or why the first that wasn't sent wasn't. [accessory] is the attachment the
     * step uses ([KioskUiState.accessoryFor]: the routine item's pick, then the lifter's default,
     * then the exercise's own). One that no link carried counts
     * as sent only when there is no motor to keep in step ([motorLinkExpected]), and an attachment
     * only if it is the one the motor was last told of ([attachmentChangeUntold]). If the attachment
     * went out but the weight didn't (it came on in between, or the link dropped), the screen is
     * still on the old step: with [disengageIfRefused] the weight is turned off, so that attachment
     * is never left under load. A weight no link carried is also taken back off the screen (the
     * target, mode and modifier [setWeight] shows before it sends), as the step stays the old one.
     * Called under [telemetryLock]; notes what became of the attachment in [changeAttachmentSend].
     * The attachment is declared to the daemon first ([declareAccessory]), so a button press that
     * lands before it can't engage on the old one; the caller keeps that declaration once the change
     * is shown ([noteChangeAttachment]) and puts the previous one back if it isn't
     * ([restoreChangeDeclaration]). Makes no suspend call.
     *
     * Both go out with require_disengaged, and the daemon answers only if it refuses one (the weight
     * came on, or its board link dropped, before it ran), after the change is shown: what is shown
     * is then owed instead ([handleLoadRefusal]). While the daemon reports its board link down,
     * neither is sent and the change waits as if no link could carry it: [sendWeight] sends with
     * `owedIfLinkLost = false` ([setWeight]), so a change held there owes nothing and says nothing
     * itself.
     */
    private fun sendAttachmentAndWeight(
        accessory: String?,
        loadFor: String?,
        disengageIfRefused: Boolean = true,
        sendWeight: () -> WeightSendResult
    ): MotorSend {
        // An off-Tonal exercise ([loadFor]): button engages held from now on, before its lowest weight goes out.
        val offTonalTarget = OffTonal.isOffTonal(_uiStateFlow.value.exercises.firstOrNull { it.id == loadFor })
        if (offTonalTarget) syncOffTonalHoldLocked(early = true)
        changeAttachmentSend = null
        declarationBeforeChange = null
        stepDeclarationBeforeChange = null
        changeWeightSeqAtStart = weightIntentSeq.get()
        if (accessory != null) {
            // Only when the attachment is going out (setAccessory below refuses it otherwise).
            if (!_uiStateFlow.value.authRequired && !isWeightCurrentlyEngaged() && !motorBoardLinkLost()) {
                declarationBeforeChange = PriorDeclaration(localDaemon.accessoryDeclaration().second)
                // Declaring the attachment a Companion's step load owes forgets what that step puts back if dropped:
                // kept until the change is shown ([noteChangeAttachment]), restored if it isn't.
                stepDeclarationBeforeChange = remoteStepLoad?.let { step -> step.declarationBefore?.let { step to it } }
                declareAccessory(accessory)
            }
            val sent = setAccessory(accessory, allowWhileEngaged = false)
            val attachment = if (sent == MotorSend.NO_LINK && attachmentChangeUntold(accessory)) {
                MotorSend.NO_LINK
            } else {
                sentUnlessMotorExpected(sent)
            }
            if (attachment != MotorSend.SENT) return attachment
            changeAttachmentSend = sent
        }
        val snapshot = snapshotOptimisticDialLocked()
        // Worked out for the exercise the change shows ([loadFor]). Off the Tonal it is always the motor's lowest weight,
        // also where the change itself would load nothing (a Free Lift pick with nothing remembered keeps the dial).
        val tracked = loadingFor(loadFor) {
            if (offTonalTarget) {
                setWeightTracked(
                    _uiStateFlow.value.weightLimits.minLb, STANDARD_PROFILE, 0,
                    allowWhileEngaged = false, owedIfLinkLost = false, byLifter = false
                )
            } else {
                sendWeight()
            }
        }
        val weight = sentUnlessMotorExpected(tracked.result)
        if (weight == MotorSend.NO_LINK) {
            restoreOptimisticDialLocked(snapshot, tracked)
        }
        if (weight == MotorSend.SENT) return MotorSend.SENT
        if (accessory != null && disengageIfRefused) disableWeight()
        return weight
    }

    /**
     * An attachment for an exercise: one still owed to the motor ([pendingAttachmentResend]), or
     * the lifter's own pick ([lifterAttachmentPick]).
     */
    private class PendingAttachment(val exerciseId: String, val accessory: String)

    /**
     * The attachment the lifter last picked ([setAccessory] with `allowWhileEngaged`), and for which
     * exercise: owed by a reconnect instead of the one that exercise resolves to while it is the one
     * shown ([attachmentOwedFor]). Cleared by a change shown with its own attachment
     * ([noteChangeAttachment]), by one the accessory gate applies for it ([noteGateAttachment]) and
     * by Finish. Guarded by [telemetryLock].
     */
    private var lifterAttachmentPick: PendingAttachment? = null
        set(value) {
            field = value
            // Mirrored for the screen, so a pick (or its clearing) redraws what reads it.
            val shown = value?.let { it.exerciseId to it.accessory }
            if (_uiStateFlow.value.shownAttachmentPick != shown) _uiStateFlow.update { it.copy(shownAttachmentPick = shown) }
        }

    /**
     * Under [telemetryLock]: the attachment [ex] should have on the motor as [ui] shows it: the
     * lifter's pick for it if any, else the one its step resolves to for the active lifter
     * ([KioskUiState.accessoryFor]: the routine item's pick, then the lifter's remembered one, then
     * their default, then the exercise's own).
     */
    private fun attachmentOwedFor(ex: Exercise, ui: KioskUiState = _uiStateFlow.value): String =
        attachmentWithPick(lifterAttachmentPick?.let { it.exerciseId to it.accessory }, ex, ui)

    /**
     * The attachment [ex] shows as [ui] has it, for the screen: the "Done off the Tonal" card's rule
     * ([attachmentOwedFor]: the lifter's pick first), from the pick as [ui] mirrors it
     * ([KioskUiState.shownAttachmentPick]), so a pick redraws the off-Tonal dial and the main thread never takes
     * [telemetryLock].
     */
    fun shownAttachmentFor(ex: Exercise, ui: KioskUiState): String = attachmentWithPick(ui.shownAttachmentPick, ex, ui)

    /** [pick] (exercise id to attachment) when it is [ex]'s, else the one its step resolves to ([KioskUiState.accessoryFor]). */
    private fun attachmentWithPick(pick: Pair<String, String>?, ex: Exercise, ui: KioskUiState): String =
        pick?.takeIf { it.first == ex.id }?.second
            ?: ui.accessoryFor(ex, ui.currentStep?.takeIf { it.exerciseId == ex.id })

    /**
     * The attachment of the exercise shown, still to be sent once a link is up and a frame reads
     * the weight off ([resendPendingAttachment]): set when a link comes back after a drop
     * ([resendAttachmentAfterReconnect]) or first connects ([declareAttachmentOnFirstConnect]),
     * when a step, exercise or workout change is shown without its attachment because no link
     * carried it ([noteChangeAttachment]), when one isn't shown though its attachment went out
     * ([restoreChangeDeclaration]), and when the daemon refused the attachment of what is shown
     * ([handleLoadRefusal]). Sent once (a refusal of it owes it again). The accessory gate holds it
     * too, so an engage sends it ahead of the enable ([markAttachmentResendPending]).
     * Cleared by a change that sends its own attachment, by the lifter picking an attachment
     * ([setAccessory]), by Finish and when the link drops (the next reconnect sets it again).
     * Guarded by [telemetryLock].
     */
    private var pendingAttachmentResend: PendingAttachment? = null

    /**
     * What the last [sendAttachmentAndWeight] did with its attachment: [MotorSend.SENT] if a link
     * carried it, [MotorSend.NO_LINK] if none did and it counted as sent (no motor expected), null
     * if it had none (or didn't get that far). Read by the change that called it, in the same
     * [telemetryLock] block ([noteChangeAttachment]).
     */
    private var changeAttachmentSend: MotorSend? = null

    /** What was declared before the change being sent declared its own attachment (see below). */
    private class PriorDeclaration(val accessory: String?)

    /**
     * Set by [sendAttachmentAndWeight] when it declared the change's attachment: what was declared
     * before (null: nothing was). Settled by the change that called it, in the same [telemetryLock]
     * block: kept if shown ([noteChangeAttachment]), put back if not ([restoreChangeDeclaration]).
     */
    private var declarationBeforeChange: PriorDeclaration? = null

    /**
     * Set by [sendAttachmentAndWeight] alongside [declarationBeforeChange]: the Companion step load whose owed
     * attachment the change declared too, and what that step had saved to put back if dropped
     * ([RemoteStepLoad.declarationBefore], which the declaration cleared). Settled with it, in the same block.
     */
    private var stepDeclarationBeforeChange: Pair<RemoteStepLoad, PriorDeclaration>? = null

    /**
     * Under [telemetryLock]: declares [accessory] (null clears it) to the daemon as the attachment
     * of the step shown, over the direct link ([LocalDaemonFailSafeClient.expectAccessoryDirect],
     * which also sends it first on every reconnect). While it differs from the daemon's active
     * attachment, a handle / bar button press can't engage. Declared when the kiosk sends or owes
     * an attachment for what it shows (a step, exercise or workout change, the lifter's pick, the
     * resend after a reconnect, one the accessory gate applies for it: see [noteGateAttachment]),
     * cleared when it leaves the workout (Finish, unless that changes the attachment) or locks. The
     * first hardware connect declares what is shown, or clears it ([declareAttachmentOnFirstConnect]),
     * so a declaration the daemon kept from before a restart doesn't outlive it. Nothing waits for
     * the reply.
     */
    private fun declareAccessory(accessory: String?) {
        // The kiosk declares it for what it shows: a Companion step load owing the same one no longer puts
        // back what was declared before it, if dropped.
        remoteStepLoad?.takeIf { it.accessory != null && it.accessory == accessory }?.declarationBefore = null
        val (declared, current) = localDaemon.accessoryDeclaration()
        if (declared && current == accessory) return
        localDaemon.expectAccessoryDirect(accessory)
    }

    /**
     * Under [telemetryLock]: the change [sendAttachmentAndWeight] declared isn't shown; declare what
     * is. If its attachment reached the motor all the same ([changeAttachmentSend]), the attachment
     * of the exercise shown is owed again ([markAttachmentResendPending]), or the daemon would hold
     * button engages on the mismatch until the next change or pick.
     */
    private fun restoreChangeDeclaration() {
        val prior = declarationBeforeChange
        declarationBeforeChange = null
        if (prior != null) declareAccessory(prior.accessory)
        // The change isn't shown: a Companion step load still owing the attachment it declared again puts back what
        // was declared before that step, if it is dropped.
        stepDeclarationBeforeChange?.let { (step, before) ->
            if (step === remoteStepLoad && step.accessory != null) step.declarationBefore = before
        }
        stepDeclarationBeforeChange = null
        if (changeAttachmentSend == MotorSend.SENT) markAttachmentResendPending()
        changeAttachmentSend = null
        settleChangeWeight(shown = false)
    }

    /**
     * Under [telemetryLock]: the attachment of the exercise now shown is owed to the motor. The
     * accessory gate holds it as its newest intent too ([MotorAccessoryGate.apply]): it goes out on
     * the next idle frame once telemetry confirms the weight off, and an engage sends it ahead of
     * the enable, so a set never starts on the attachment the motor had instead. Whichever goes out
     * first, the other doesn't send it again ([resendPendingAttachment]). If it is [companion], a
     * Companion's attachment the daemon refused, the gate marks it so no engage carries it unflagged
     * ([MotorAccessoryGate.heldForCompanion]): it goes out only flagged.
     */
    private fun markAttachmentResendPending(companion: String? = null) {
        val ex = _uiStateFlow.value.activeExercise
        pendingAttachmentResend = if (ex != null) PendingAttachment(ex.id, attachmentOwedFor(ex)) else null
        pendingAttachmentResend?.let {
            // Declared before the resend goes out (on a weight-off frame), so the daemon holds button
            // engages until it lands.
            declareAccessory(it.accessory)
            motorAccessoryGate.apply(it.accessory, companion = it.accessory.equals(companion, ignoreCase = true))
        }
    }

    /**
     * Under [telemetryLock], as a step, exercise or workout change is shown: if a link carried its
     * attachment, nothing is owed any more; if none did, the attachment now shown is owed. Either
     * way it replaces the lifter's earlier pick ([lifterAttachmentPick]).
     */
    private fun noteChangeAttachment() {
        declarationBeforeChange = null // shown: its declaration stays
        stepDeclarationBeforeChange = null
        if (changeAttachmentSend != null) lifterAttachmentPick = null
        when (changeAttachmentSend) {
            MotorSend.SENT -> pendingAttachmentResend = null
            MotorSend.NO_LINK -> markAttachmentResendPending()
            else -> Unit
        }
        changeAttachmentSend = null
        settleChangeWeight(shown = true)
    }

    /**
     * Under [telemetryLock]: the accessory gate applied [accessory] as the attachment of the step
     * shown (a lifter switch, a default saved in settings, a free-lift partner rotation, leaving a
     * routine, the first hydrated send). It is declared, like a change's, and replaces the lifter's
     * earlier pick and anything owed for the exercise shown, so a reconnect owes it instead.
     */
    private fun noteGateAttachment(accessory: String) {
        lifterAttachmentPick = null
        val shownId = _uiStateFlow.value.activeExercise?.id
        pendingAttachmentResend = pendingAttachmentResend?.takeIf { it.exerciseId == shownId }
            ?.let { PendingAttachment(it.exerciseId, accessory) }
        declareAccessory(accessory)
    }

    /**
     * A motor link is back after a drop ([start]): a step, exercise or workout change shown while
     * it was down (once no motor was expected any more, see [motorLinkExpected]; one that kept the
     * attachment, see [attachmentChangeUntold]), or a pick made then, never reached the motor; nor
     * may the attachment shown, if the daemon restarted meanwhile. The attachment of the exercise
     * shown (the lifter's pick for it, if any) is resent once a telemetry frame from that link
     * reads the weight off ([resendPendingAttachment]); not the weight, which the lifter may have
     * set since.
     */
    private fun resendAttachmentAfterReconnect() {
        synchronized(telemetryLock) { markAttachmentResendPending() }
    }

    /**
     * The hardware reads connected for the first time since [start]. The daemon may have kept a
     * declaration from before a restart (of the kiosk, the device or the daemon) that no longer
     * matches its active attachment, holding button engages with nothing on screen to clear it. As
     * after a reconnect, the attachment of the exercise shown is declared and owed
     * ([markAttachmentResendPending]); with none shown, the declaration is cleared (null), and with
     * it a kept one.
     */
    private fun declareAttachmentOnFirstConnect() {
        synchronized(telemetryLock) {
            markAttachmentResendPending()
            if (pendingAttachmentResend == null) declareAccessory(null)
        }
    }

    /**
     * Called by [handleTelemetryFrame], under [telemetryLock], for a live [frame] already made the
     * current one: with an attachment owed, the hardware connected and the weight reading off,
     * sends it (refused if the weight reads on by then), but only while the exercise it is for is
     * still the one shown, with that attachment. Sent once: cleared when sent, when the accessory
     * gate already sent it (it is on its way), or when the exercise shown is another; otherwise
     * tried again on the next frame that reads off. Not on a frame that moved telemetry
     * to the other source ([sourceSwitched]), which may be a stale cached one: it waits for the
     * next from that source. Nor while the daemon reports its motor board link down, or a refusal's
     * backoff runs ([loadRefusalRetryAtMs]): the daemon would refuse it again. Nothing to do on most
     * frames.
     */
    private fun resendPendingAttachment(frame: TelemetryFrame, sourceSwitched: Boolean) {
        val pending = pendingAttachmentResend ?: return
        if (sourceSwitched || frame.weightEnabled || frame.linkLost) return
        if (monotonicNowMs() < loadRefusalRetryAtMs) return
        val ui = _uiStateFlow.value
        if (!ui.hardwareConnected) return
        val ex = ui.activeExercise
        if (ex == null || ex.id != pending.exerciseId || !attachmentOwedFor(ex, ui).equals(pending.accessory, ignoreCase = true)) {
            pendingAttachmentResend = null
            return
        }
        // The gate already sent it (on an idle frame, or ahead of an engage) and telemetry hasn't
        // shown it arriving yet: a second copy changes nothing, but would keep that connection
        // pinned (see MotorAccessoryGate.route).
        if (motorAccessoryGate.isInFlight(pending.accessory)) {
            pendingAttachmentResend = null
            return
        }
        if (setAccessory(pending.accessory, allowWhileEngaged = false) == MotorSend.SENT) {
            pendingAttachmentResend = null
        }
    }

    /**
     * Runs under [motorAccessoryGate]'s lock, so it must stay non-blocking (sends only queue). Uses
     * [route] when the gate gives one (the connection of a change not yet shown arriving), else the
     * local link, else the server. Returns the socket that accepted it, or null; then the gate keeps
     * the change for the next idle frame (or, for a step change, the caller holds the step).
     * [requireDisengaged]: an automatic change (see [MotorAccessoryGate]), which the daemon refuses
     * while the weight is engaged; false for a lifter's pick.
     */
    private fun sendAccessoryToMotor(accessory: String, route: Any?, requireDisengaged: Boolean): Any? {
        val ws = pickMotorSocket(route) ?: return null
        val local = localDaemon.currentSocket()
        if (sendAccessoryOn(ws, ws === local, accessory, requireDisengaged)) return ws.also { noteAttachmentCarried(accessory) }
        // Free to choose (no change of ours pins a connection) and the local socket refused it
        // (e.g. it is closing): the server, if it can reach the daemon.
        if (route != null || ws !== local) return null
        val server = serverWs?.takeIf { canSendMotorViaServer() } ?: return null
        return server.takeIf { sendAccessoryOn(it, false, accessory, requireDisengaged) }?.also { noteAttachmentCarried(accessory) }
    }

    /**
     * A link carried [accessory] to the motor ([lastCarriedAccessory], [motorLinkSeenAtMs]). Called
     * for every set_accessory that went out, under the accessory gate's lock: no other lock here.
     */
    private fun noteAttachmentCarried(accessory: String) {
        carried(true)
        lastCarriedAccessory = accessory
    }

    /**
     * The daemon refused a load this kiosk sent with require_disengaged on [via] ([viaLocal]: the
     * local link; else the server, which relays the daemon's replies to all of its clients):
     * [command] set_accessory or set_weight, [code] ENGAGED (the weight was on when it ran) or
     * LINK_LOST (its motor board link was down). The motor kept what it had. The reply names no
     * request and none comes on success, so it counts only for this kiosk's last send of that
     * command, and only if that went out flagged on [via] (a weight also only while it is still the
     * newest asked for): see [MotorAccessoryGate.noteRefused] and [oweRefusedWeight]. A refusal of an
     * earlier send is moot (the later one's own outcome settles what the motor has), and nothing is
     * ever put back, so a late reply can't undo a newer change: only what is shown now is owed.
     *
     * The change was already shown (send-before-show) and isn't undone. Like one shown without its
     * attachment because no link carried it ([noteChangeAttachment]), what is shown is owed and goes
     * out once the weight reads off with the board link up: its attachment through the resend
     * ([oweShownAttachment]: declared, held by the accessory gate) unless the link's telemetry shows
     * the motor has it anyway, its weight through [owedWeight]. Until it lands no set starts on the
     * old attachment: the daemon holds a button press while its attachment differs from the one
     * declared, and the kiosk's engage sends the held one ahead of its enable ([engageHandoff]).
     * The lifter is told. Loads sent again wait for a backoff first ([noteLoadRefusal]). Called on
     * the link's reader thread; non-blocking.
     */
    private fun handleLoadRefusal(via: WebSocket, viaLocal: Boolean, command: String, code: String) {
        val now = monotonicNowMs()
        val message = synchronized(telemetryLock) {
            noteLoadRefusal(now)
            val owed = when (command) {
                "set_accessory" -> motorAccessoryGate.noteRefused(via)?.let {
                    oweShownAttachment(viaLocal, reportCurrent = !it.afterOther, companion = it.accessory.takeIf { _ -> it.companion })
                } == true
                // Owed: held until it is back on the motor.
                "set_weight" -> oweRefusedWeight(via, viaLocal, now).also { if (it) holdButtonForRefusedWeightLocked() }
                else -> false
            }
            if (owed) loadRefusedMessage(code, now) else null
        }
        message?.let { _effectsFlow.tryEmit(KioskEffect.ShowMessage(it)) }
    }

    /**
     * Under [telemetryLock]: what to tell the lifter about a load of what is shown that isn't loaded
     * yet ([code]: why, ENGAGED or LINK_LOST), or null while locked, or if they were told within
     * [LOAD_REFUSED_MESSAGE_GAP_MS]: one message for a change's attachment and weight, which are
     * refused each on its own.
     */
    private fun loadRefusedMessage(code: String, now: Long): String? {
        if (_uiStateFlow.value.authRequired || (now - loadRefusedShownAtMs) in 0L..LOAD_REFUSED_MESSAGE_GAP_MS) return null
        loadRefusedShownAtMs = now
        return if (code == LOAD_REFUSED_LINK_LOST) LOAD_REFUSED_MOTOR_LINK else LOAD_REFUSED_WEIGHT_ON
    }

    /**
     * Under [telemetryLock]: a refusal tells that the weight is on, or the board link down, possibly
     * before any frame does (the reply can beat the next frame), so loads the kiosk sends by itself
     * again ([automaticLoadAllowed], [resendPendingAttachment], [deliverOwedWeight]) wait
     * [LOAD_REFUSAL_BACKOFF_MS] first; refusals that keep coming double it, up to
     * [LOAD_REFUSAL_BACKOFF_MAX_MS], so a daemon that keeps refusing gets one try per backoff. A
     * change's attachment and weight, refused together, count once.
     */
    private fun noteLoadRefusal(now: Long) {
        val since = now - lastLoadRefusalAtMs
        loadRefusalStreak = when {
            lastLoadRefusalAtMs <= 0L || since !in 0L..LOAD_REFUSAL_STREAK_MS -> 1
            since < LOAD_REFUSAL_BURST_MS -> loadRefusalStreak.coerceAtLeast(1)
            else -> loadRefusalStreak + 1
        }
        lastLoadRefusalAtMs = now
        val backoff = LOAD_REFUSAL_BACKOFF_MS shl (loadRefusalStreak - 1).coerceIn(0, 5)
        loadRefusalRetryAtMs = now + backoff.coerceAtMost(LOAD_REFUSAL_BACKOFF_MAX_MS)
    }

    /**
     * Under [telemetryLock], once the daemon refused this kiosk's last attachment change: owes the
     * attachment of what is shown now (the lifter's pick for it, else the one its step resolves to),
     * unless the link's telemetry shows the motor has it anyway (the change kept the attachment,
     * or an earlier one already put it there). That report counts only if [reportCurrent]: not when
     * another change of the kiosk's went out ahead of the refused one on that link
     * ([MotorAccessoryGate.Refusal.afterOther], say Next twice within one frame). The daemon applied
     * that one first, and the last frame may predate it: the motor may have another attachment than
     * it shows. Owing one the motor has costs only a resend. Returns whether one is owed. [companion]:
     * the refused change was a Companion's attachment ([MotorAccessoryGate.Refusal.companion]); owed
     * again, it goes out only flagged ([markAttachmentResendPending]).
     */
    private fun oweShownAttachment(viaLocal: Boolean, reportCurrent: Boolean, companion: String? = null): Boolean {
        val ui = _uiStateFlow.value
        val ex = ui.activeExercise ?: return false
        val owed = attachmentOwedFor(ex, ui)
        val reported = if (viaLocal) localDaemon.lastLocalTelemetry.value?.accessory else serverLastSeenAccessory
        if (reportCurrent && owed.equals(reported, ignoreCase = true)) return false
        if (ui.authRequired) {
            // Locked: nothing is declared (a button press isn't held for a step not shown), but it
            // is still owed. The gate holds it until unlocked with the weight off, and the kiosk's
            // next engage sends it first.
            pendingAttachmentResend = PendingAttachment(ex.id, owed)
            motorAccessoryGate.apply(owed, companion = owed.equals(companion, ignoreCase = true))
            return true
        }
        markAttachmentResendPending(companion)
        return pendingAttachmentResend != null
    }

    /**
     * Under [telemetryLock], for a live [frame] from [source] just made the current one: a flagged
     * `set_weight` that link carried ([lastWeightSend]) whose load the frame shows has gone in (the
     * daemon runs commands in order; or the motor had that load already, and a refusal would cost
     * nothing), so no later refusal is its own. It is retired: an unmarked refusal of another
     * client's load (`server-app` can send a second refusal unmarked) owes nothing
     * ([oweRefusedWeight]). Unflagged sends are kept for [takeUnflaggedWeightRefusal].
     *
     * The frame counts only if it can't predate the send before it ([WeightSend.loadBefore]): that
     * one asked for the same load (or there was none), or a frame on this link had already shown it
     * go in. Otherwise a frame built before both (Next, then Prev within one frame) can show the old
     * load, while the motor takes the first send and refuses this one.
     *
     * Nor does a frame that comes in before the send or within [WEIGHT_SHOWN_AFTER_SEND_MS] after
     * it (one that came in before, then waited for the locks while the send went out, included): it can have
     * been built before the daemon had it, on another client's pick of the same load (then another,
     * and an engage), and the daemon's refusal of this send would find nothing to owe. A frame later
     * than that was built after the daemon had the send (its refusal comes back within
     * milliseconds). [arrivedAtMs] is when the frame came in, read before the locks, so a frame
     * held up behind a long locked step can't count as a later one.
     *
     * The cost: a send whose load another client changed within that window is never shown again,
     * so it is never retired, and an unmarked refusal of that client's next load in the
     * [MotorAccessoryGate.REFUSAL_MATCH_MS] window owes this kiosk's older load (two quick flagged
     * sends of the kiosk's own, such as Next, Next, do the same for the second). That older load
     * then goes out over the other client's pick, though only once the weight reads off. Retiring
     * on such a frame instead loses a refused kiosk load, with nothing left to retry it. Takes [weightSendLock] (allowed under
     * [telemetryLock]); no I/O.
     */
    private fun retireShownWeightSend(frame: TelemetryFrame, source: TelemetrySource, arrivedAtMs: Long) {
        val via = when (source) {
            TelemetrySource.SERVER -> serverWs
            TelemetrySource.LOCAL -> localDaemon.currentSocket()
            TelemetrySource.NONE -> null
        } ?: return
        val now = arrivedAtMs
        synchronized(weightSendLock) {
            val sent = lastWeightSend ?: return
            if (!sent.requireDisengaged || sent.via !== via || !sent.command.isShownBy(frame)) return
            // Negative too: a frame that came in before the send, then waited for the locks while it went out.
            if (now - sent.atMs < WEIGHT_SHOWN_AFTER_SEND_MS) return
            val afterLoadBefore = sent.loadBefore?.isSameLoadAs(sent.command) != false || sent.loadBeforeShownOn === via
            if (!afterLoadBefore) return
            lastWeightSend = null
            lastWeightLoadShownOn = via
            // Built after the daemon had every earlier send (it runs them in order): the motor has this one's load.
            otherLoadSinceShown = false
        }
    }

    /**
     * Under [telemetryLock], once the daemon refused a set_weight on [via]: owes this kiosk's last
     * one ([owedWeight]) if it went out flagged on [via] and is still the newest weight asked for (no
     * weight of the lifter's own, other load, step change or Finish since), unless the link's own
     * telemetry shows the motor has that load anyway. That report counts only if no `set_weight`
     * since a frame last showed one go in asked for another load ([otherLoadSinceShown]): that one
     * can have gone in after the last frame (say Next twice within one frame, or 60, 30, 30 lb with
     * both 30 lb refused), and the motor be on it. Returns whether it is owed.
     */
    private fun oweRefusedWeight(via: WebSocket, viaLocal: Boolean, now: Long): Boolean = synchronized(weightSendLock) {
        // Under the lock a send holds until it is recorded: a reply that beat its sender's record
        // waits here for it.
        val sent = lastWeightSend ?: return false
        if (!sent.requireDisengaged || sent.via !== via) return false
        if ((now - sent.atMs) !in 0L..MotorAccessoryGate.REFUSAL_MATCH_MS) return false
        // Each send counts once. The motor kept the load it had.
        lastWeightSend = null
        lastWeightLoad = sent.loadBefore
        lastWeightLoadShownOn = sent.loadBeforeShownOn
        if (sent.seq != weightIntentSeq.get() || staleSessionWeightLocked(sent.seq)) return false
        // Not the optimistic copy shown (setWeight already put this load on it): the daemon's own.
        val reported = if (viaLocal) localDaemon.lastLocalTelemetry.value else lastServerLiveFrame
        val c = sent.command
        val reportCurrent = !otherLoadSinceShown
        if (reportCurrent && reported != null && c.isShownBy(reported)) return false
        owedWeight = OwedWeight(sent.seq, c, heldAuto = sent.seq == heldAutoWeightSeq)
        true
    }

    /**
     * A weight the kiosk made by itself ([setWeight] with `allowWhileEngaged = false`) that isn't
     * sent because the daemon reports its motor board link down (it would refuse it): the newest
     * weight ([weightIntentSeq]), owed as if the daemon had refused it with LINK_LOST
     * ([owedWeight]), in place of any weight owed before. It goes out once the link is back with
     * the weight off, or ahead of the kiosk's next engage. The lifter is told, as for that refusal.
     * Takes [weightSendLock], then [telemetryLock]: not called under [weightSendLock]. Returns the
     * [weightIntentSeq] it is owed under.
     */
    private fun oweWeightUntilLinkBack(command: WeightCommand): Long {
        val seq = synchronized(weightSendLock) {
            weightIntentSeq.incrementAndGet().also { owedWeight = OwedWeight(it, command) }
        }
        val now = monotonicNowMs()
        val message = synchronized(telemetryLock) { loadRefusedMessage(LOAD_REFUSED_LINK_LOST, now) }
        message?.let { _effectsFlow.tryEmit(KioskEffect.ShowMessage(it)) }
        return seq
    }

    /**
     * Called by [handleTelemetryFrame], under [telemetryLock], for a live [frame] already made the
     * current one: sends the weight a refusal left owed ([owedWeight]) while it is still the newest
     * asked for, once the hardware is connected, the frame reads the weight off with the board link
     * up, no engage request is unresolved ([loadBlockedNow]) and a refusal's backoff is over; a
     * refusal of it owes it again. Not on a frame that came in ([arrivedAtMs]) more than
     * [MotorAccessoryGate.TELEMETRY_FRESH_MS] ago: one held up behind the locks no longer says the
     * weight is off now, so the weight stays owed for the next frame. Not while reps are counted
     * on what is shown: that set was lifted at the weight the motor kept, and is logged at it (the
     * next one gets the owed weight, unless the step's advance sends its own). Still owed if no link
     * takes it after all. Nothing to do on most frames.
     */
    private fun deliverOwedWeight(frame: TelemetryFrame, sourceSwitched: Boolean, arrivedAtMs: Long) {
        synchronized(weightSendLock) {
            val owed = owedWeight ?: return
            if (owed.seq != weightIntentSeq.get()) {
                owedWeight = null
                return
            }
            if (dropOwedWeightForAnotherLifterLocked(owed)) return
            if (heldAutoOwedOverHandRepsLocked(owed)) return
            // The board's count, by design: a +1 / −1 correction never changes what the motor is
            // sent. So a set counted only by hand (the board counted nothing) doesn't hold an owed
            // weight back: it goes out at the next weight-off frame, and that set, if logged after,
            // is logged at the new weight the frame then shows, not the one it was lifted at, as a
            // set the board counted nothing for already is when logged through "No reps counted".
            // Rare: it needs a weight change the daemon refused still owed when such a set's weight
            // goes off. Reading the corrected count here would let a tap hold back or release a motor send.
            if (sourceSwitched || frame.weightEnabled || frame.linkLost || setRepTracker.countedReps > 0) return
            if ((monotonicNowMs() - arrivedAtMs) !in 0L..MotorAccessoryGate.TELEMETRY_FRESH_MS) return
            val ui = _uiStateFlow.value
            if (ui.authRequired || !ui.hardwareConnected || monotonicNowMs() < loadRefusalRetryAtMs) return
            // Nor while an engage request no frame has resolved may be turning the weight on
            // ([loadBlockedNow], lock-free): the daemon would refuse it and the backoff would grow.
            if (isWeightCurrentlyEngaged() || motorBoardLinkLost() || loadBlockedNow()) return
            // A Companion's step weight waits for its own attachment, which goes first.
            if (remoteStepLoad?.let { it.accessory != null && it.hasWeight && it.seq == owed.seq } == true) return
            // In standard if experimental modes were turned off while it was owed: setWeight would refuse it each time.
            val c = deliverableCommand(owed.command)
            // Sent: the newest weight now, whose own refusal would owe it again.
            if (setWeight(
                    c.weightLb, c.mode, c.modifierPct, allowWhileEngaged = false, owedIfLinkLost = false,
                    askedModifierPct = c.askedModifierPct, askedWeightLb = c.askedWeightLb,
                    sizedUnderMaxLb = c.sizedUnderMaxLb
                ) == MotorSend.SENT
            ) {
                owedWeight = null
                owedWeightDelivered = OwedWeightDelivery(owed.seq, weightIntentSeq.get(), c)
                // Refused again, still a held AUTO step's weight
                if (owed.heldAuto) heldAutoWeightSeq = weightIntentSeq.get()
                // Still the same lifter's weight, if it was one ([lifterWeightSeq]).
                if (owed.seq == lifterWeightSeq) lifterWeightSeq = weightIntentSeq.get()
            }
        }
    }

    /**
     * In an engage's handoff ([engageHandoff], under the accessory gate's lock, so no frame runs
     * [deliverOwedWeight] meanwhile): the weight a refusal left owed for what is shown goes out on
     * [ws] ahead of the enable, with require_disengaged, so the set starts at it. As in
     * [deliverOwedWeight], not once reps are counted on what is shown, nor with the board link down.
     * Sent and recorded under [weightSendLock], like [setWeight]'s: refused again, it is owed again.
     */
    private fun carryOwedWeight(ws: WebSocket, viaLocal: Boolean) {
        val c = synchronized(weightSendLock) {
            val owed = owedWeight ?: return
            // The board's count, by design, as in deliverOwedWeight (a set counted only by hand
            // doesn't hold the owed weight back, and is logged at it if logged after).
            if (owed.seq != weightIntentSeq.get() || setRepTracker.countedReps > 0 || motorBoardLinkLost()) return
            if (dropOwedWeightForAnotherLifterLocked(owed)) return
            if (heldAutoOwedOverHandRepsLocked(owed)) return
            // Not a Companion's step weight ahead of its attachment, which only a frame sends
            // ([deliverOwedRemoteAttachment]): the set would start at the new weight on the old attachment.
            if (remoteStepLoad?.let { it.accessory != null && it.hasWeight && it.seq == owed.seq } == true) return
            // Within the daemon's range as it is now, as setWeight sends it, and in standard if experimental modes were
            // turned off while it was owed.
            val c = deliverableCommand(owed.command)
            val atMs = monotonicNowMs()
            // Not taken: the enable can't go out on this socket either, and it is still owed.
            if (!sendWeightOn(ws, viaLocal, c, requireDisengaged = true)) return
            owedWeight = null
            val sentSeq = noteWeightSent(ws, atMs, c, requireDisengaged = true)
            owedWeightDelivered = OwedWeightDelivery(owed.seq, sentSeq, c)
            if (owed.heldAuto) heldAutoWeightSeq = sentSeq
            if (owed.seq == lifterWeightSeq) lifterWeightSeq = weightIntentSeq.get()
            c
        }
        _telemetryFlow.update { it.copy(targetWeightLb = c.weightLb, profileMode = c.mode, modifierPct = c.modifierPct) }
        noteDialShows(c)
        // Delivered: a lowered owed load is said now ([noteLoweredLoad]), not when it was owed.
        noteLoweredLoad(c, _uiStateFlow.value.weightLimits, handChange = false)
        carried(true)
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
     * [refreshAppState], which also runs before the passcode check. Declared like any attachment
     * the kiosk owes for what it shows ([noteGateAttachment]).
     */
    private fun syncMotorAccessoryAfterHydration() {
        if (_uiStateFlow.value.authRequired) return
        // Until an attachment resolves (e.g. the exercise list is still empty), stay retryable.
        // Read before the flag: a hand pick that lands while this runs bumps it, and wins.
        val gateGeneration = motorAccessoryGate.generation
        val accessory = _uiStateFlow.value.activeAccessory ?: return
        if (motorAccessoryHydrated.compareAndSet(false, true)) {
            synchronized(telemetryLock) {
                if (motorAccessoryGate.applyIfUnchangedSince(accessory, gateGeneration)) noteGateAttachment(accessory)
            }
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

    // --- Remembered settings: each lifter's last settings per exercise ---

    /**
     * What a set log read about the lift in its snapshot, under [telemetryLock] and before anything
     * suspends ([logCompletedSetInternal], [logRemoteSet]): the lift number ([liftSeq]), whether the
     * weight was still engaged (logged mid-lift), the last lift released with reps
     * ([lastReleasedLift]), the attachment the kiosk had on the motor for the exercise shown, and
     * the lifter and exercise shown then ([lifterId], [exerciseId]): the engaged lift is theirs, and
     * a phone log for another lifter or exercise is not that lift. [releasedCountId] is the count the
     * released lift was released with ([lastReleasedLiftCountId]); [countId] the count held then
     * ([SetRepTracker.countId]).
     */
    private class LiftAtLog(
        val liftId: Long,
        val engaged: Boolean,
        val released: RememberedLift?,
        val accessory: String?,
        val lifterId: String?,
        val exerciseId: String?,
        val releasedCountId: Long,
        val countId: Long,
        val reduced: ReducedProgramSet? = null,
        /** The held count's full-weight reps from before a pause ([pausedFullRepsLocked]). */
        val pausedReps: Int = 0
    ) {
        /** This snapshot with no released lift: a kiosk log passes the lift it logged itself ([rememberLoggedLocked]). */
        fun withoutReleased(): LiftAtLog =
            LiftAtLog(liftId, engaged, null, accessory, lifterId, exerciseId, NO_COUNT_ID, countId, reduced, pausedReps)

        /** The released lift if it was released with the count [countId] (read with the reps logged). */
        fun countedLift(countId: Long): CountedLift = CountedLift(released?.takeIf { releasedCountId == countId })

        companion object {
            val NONE = LiftAtLog(0L, false, null, null, null, null, NO_COUNT_ID, NO_COUNT_ID)
        }
    }

    /**
     * The lift released with a held count ([SetRepTracker.countId], [lastReleasedLift]), taken with that
     * count; [lift] null when no lift was released with it (none yet, or nothing counted in its engagement).
     */
    private class CountedLift(val lift: RememberedLift?)

    /** Under [telemetryLock]: the lift released with the count held now. */
    private fun countedLiftLocked(): CountedLift =
        CountedLift(lastReleasedLift?.takeIf { lastReleasedLiftCountId == setRepTracker.countId })

    /** Under [telemetryLock]: see [LiftAtLog]. [ui] is the snapshot's state. */
    private fun liftAtLogLocked(telemetry: TelemetryFrame, ui: KioskUiState, accessory: String?): LiftAtLog =
        LiftAtLog(
            liftSeq.get(), telemetry.weightEnabled, lastReleasedLift, accessory, ui.activeUser?.id, ui.activeExercise?.id,
            lastReleasedLiftCountId, setRepTracker.countId, reducedLift, pausedFullRepsLocked()
        )

    /** Under [telemetryLock]: the held count's full-weight reps from before a pause ([RememberedLift.pausedReps]). */
    private fun pausedFullRepsLocked(): Int =
        (setRepTracker.pausedReps - assistedRepTracker.pausedLighterReps).coerceAtLeast(0)

    /**
     * Under [telemetryLock], for a kiosk set log ([logCompletedSetInternal]): the lift whose reps the set
     * holds, as captured at its release ([LiftAtLog.released]), so the set is logged (and remembered) at
     * the weight, mode and modifier it was lifted at, not at the dial at the tap, which can have moved
     * since (the lifter setting up their next set). The lift released with the count the logged reps
     * were taken from ([counted]: read with them, or at the release for the release auto-log), by
     * [lifterId] on [exerciseId], and not logged yet ([lastLoggedLiftId]). That count ends with a log,
     * a reset, a lifter, step or exercise change, and a later engagement's counted rep, which replaces
     * it (also when a correction then takes that rep back). A re-grip since that has counted nothing
     * leaves it the count held ([SetRepTracker]: the latest engagement that counts wins), also while
     * that re-grip is still engaged at the log. The release auto-log logs the reps taken at the release,
     * so it is logged at the lift released with them, as captured then, even if a later lift has
     * counted or been released by the time it runs (it waited for another log). Otherwise null: the log
     * records the snapshot's load (the lift in hand when logged with the weight on, the load shown when
     * there is no lift of its own), or, for a count a later engagement started after the snapshot, the
     * load shown when that count was read.
     */
    private fun releasedLiftForLogLocked(counted: CountedLift, lifterId: String, exerciseId: String): RememberedLift? =
        counted.lift?.takeIf { it.liftId > lastLoggedLiftId && it.lifterId == lifterId && it.exerciseId == exerciseId }

    /**
     * Under [telemetryLock], from the frame handler: a live frame showed the weight engage. A new lift
     * ([liftSeq]); once the weight has been seen off, the lifter taking over from the launch restore.
     * Notes only: never suspends, takes no other lock, and starts nothing else.
     */
    private fun onEngageLocked() {
        liftSeq.incrementAndGet()
        // Freeze the step here. A request for the next set can arrive before release.
        reducedLift = reducedProgramSet?.takeIf {
            it.session == localEngine.getSessionState().activeSessionId && it.user == activeLifterKey()
        }
        repsCountedThisLift = false
        // A new engagement's count replaces the held one ([SetRepTracker.noteLogged]: also below the step's
        // target): a logged lift's reps no longer in it
        consumedRepsGeneration = -1L
        if (launchRestoreSawWeightOff) markLaunchRestoreTakenOver()
    }

    /**
     * Under [telemetryLock], from the frame handler, for each live frame: the board's count rose while
     * the weight was engaged (or in the frame that releases it), so this lift counted reps of its own
     * ([repsCountedThisLift]). The held set count can't tell: it keeps the previous lift's reps across
     * a re-engage that counts nothing. Notes only.
     */
    private fun noteLiftRepsLocked(frame: TelemetryFrame, oldReps: Int, wasEnabled: Boolean) {
        if ((frame.weightEnabled || wasEnabled) && frame.repCount > oldReps) repsCountedThisLift = true
    }

    /**
     * A takeover from the launch restore that claims no [exerciseChangeSeq]: the restore never moves
     * the screen after it. [launchRestoreTakenOver] first, so an attempt releasing its claim to retry
     * sees it (and puts [launchSettingsRestored] back) or is followed by this set. Under [telemetryLock],
     * which the restore's check and send hold too ([applyExerciseChange]): a takeover lands either before
     * that check (the restore sees it and sends nothing) or after its send (the lifter's own change then
     * goes out after the restore's and wins), never in between. Re-entrant for callers already under it;
     * never called under [weightSendLock].
     */
    private fun markLaunchRestoreTakenOver() = synchronized(telemetryLock) {
        launchRestoreTakenOver.set(true)
        launchSettingsRestored.set(true)
    }

    /**
     * Bumped under [telemetryLock] by every weight, mode or modifier the lifter sets by hand
     * ([setWeight] with `byLifter`, before it is sent; the kiosk's own buttons once the change took effect,
     * still under that lock: [sendHandChangeLocked]). Unlike [weightIntentSeq], nothing the kiosk sends by itself moves it (an owed
     * weight delivered, a step's load). A load the kiosk makes after a lifter switch ([switchUser]) checks
     * it and sends under that lock: a hand change either came before (and the load doesn't replace it) or
     * goes out after the load (a +/- tap worked out before the load went out goes out for no one: [weightLoadSeq]).
     * The kiosk's weight buttons send nothing once the new lifter is shown until a load moved the dial or the switch
     * ended, unless the weight is on ([switchLoadWait]); one pressed after that wait's bound ran out, or under load,
     * is theirs, made on the load they
     * see: it goes out, and the switch's load doesn't replace it (a Work-In partner's, [applyWorkInWeight], does).
     */
    private val lifterWeightChangeSeq = AtomicLong(0L)

    private fun noteLifterWeightChange() = synchronized(telemetryLock) { lifterWeightChangeSeq.incrementAndGet() }

    /**
     * Bumped when a held AUTO step's weight goes to the motor ([loadAutoWeightHeldLocked]): a lifter switch's
     * suggested weight, worked out before it, never goes out over it. Not [lifterWeightChangeSeq]: that is the
     * lifter's own weight, which a held load never replaces.
     */
    private val heldAutoLoadSeq = AtomicLong(0L)

    /** Unit tests only: shows the engine's session state, as [start]'s collector does (a test that doesn't start). */
    internal fun mirrorSessionStateForTest() = _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) }

    /** Unit tests only: how many weight changes the lifter made by hand ([noteLifterWeightChange]). */
    internal fun lifterWeightChangesForTest(): Long = lifterWeightChangeSeq.get()

    /** Unit tests only: runs [block] holding [telemetryLock], as a path that sends under it does. */
    internal fun <T> withTelemetryLockForTest(block: () -> T): T = synchronized(telemetryLock) { block() }

    /**
     * The lifter set the weight, mode, modifier or attachment by hand ([setWeight] with `byLifter`, a
     * change on the kiosk's own buttons that took effect ([sendHandChangeLocked]), [setAccessory], [setAccessoryUnlessLoaded]): they took
     * over, so a launch restore still waiting (for bootstrap, the boot handoff or a first frame) never
     * replaces what they chose.
     */
    private fun noteLifterTookOverLaunchRestore() {
        markLaunchRestoreTakenOver()
    }

    /**
     * After [refreshAppState] publishes the session state read from the database: the lifter shown
     * changed from the one the previous refresh showed. Only refreshes are compared: before the
     * first one, the state can still show a lifter from the previous run's cache (or the first in
     * the list), and the engine's session mirror can publish the saved lifter over it, which is not
     * a switch. A lifter switch is a takeover, also one
     * made without [switchUser] (a phone starting a session for another lifter: the engine's
     * createSession makes them active and the refresh only publishes it), so a launch restore still
     * waiting never loads the previous lifter's settings over the new one. The first lifter shown at
     * startup (nothing shown before) is not a switch.
     */
    private fun noteActiveLifterShown(lifterId: String?) {
        if (lifterId.isNullOrBlank()) return
        val previous = lastShownLifterId.getAndSet(lifterId)
        if (previous != null && previous != lifterId) noteLifterTookOverLaunchRestore()
    }

    /**
     * Under [telemetryLock], from the frame handler's release edge, before the accessory gate's held
     * change is flushed (which can change the attachment). Also on the first live frame from a link
     * the kiosk just switched to: like the engage, it only notes, and the lift's log needs it then
     * (with the weight off at the tap, the log remembers what the release captured).
     *
     * A lift released with reps counted is remembered as lifted, for the lifter and exercise shown.
     * A Free Lift lift saves its weight, mode and modifier and its attachment; a routine step only
     * its attachment. A release with nothing counted in that engagement ([repsCountedThisLift]: by
     * the board, or by hand with the weight on) remembers nothing, even while the held set count
     * still shows an earlier lift's reps. Notes the in-memory cache
     * and queues the save only.
     */
    private fun onReleaseLocked(frame: TelemetryFrame, ui: KioskUiState, setReps: Int) {
        // At the edge, before any next engage: a cutout report that sees a newer lift also sees this release
        cutouts.onReleased(liftSeq.get(), monotonicNowMs())
        // The held count can still be the previous lift's (a re-engage at a new weight that counted nothing)
        // A mid-lift log's reps still in the held count belong to the logged lift, not this one
        val consumed = setRepTracker.generation == consumedRepsGeneration
        val ownReps = if (consumed) setReps - consumedReps else setReps
        if (ownReps <= 0 || !repsCountedThisLift) return
        // Only full-weight reps count toward Auto-Adjust's rep goal (a +1 by hand is a full rep)
        val fullReps = AssistedRepTracker.releasedFullReps(
            ownReps, assistedRepTracker.lighterRepsFor(setRepTracker.generation), if (consumed) consumedLighterReps else 0
        )
        val liftId = liftSeq.get().takeIf { it != 0L } ?: return
        val lifter = ui.activeUser ?: return
        val exercise = ui.activeExercise ?: return
        val lift = RememberedLift(
            lifterId = lifter.id,
            exerciseId = exercise.id,
            routineTargetReps = ui.currentStep?.takeIf { it.exerciseId == exercise.id }?.targetReps
                ?: reducedLift?.repsFor(lifter.id, exercise.id),
            weightLb = frame.targetWeightLb,
            mode = frame.profileMode,
            modifierPct = frame.modifierPct,
            accessory = attachmentOwedFor(exercise, ui),
            reps = ownReps,
            liftId = liftId,
            logged = false,
            adjustReps = fullReps,
            pausedReps = pausedFullRepsLocked()
        )
        lastReleasedLift = rememberLocked(withAutoFieldsLocked(lift, ui.currentStep, ui))
        lastReleasedLiftCountId = setRepTracker.countId
    }

    /**
     * Under [telemetryLock], once a set is saved ([logCompletedSetInternal] right after it is
     * committed, [logRemoteSet] when it is the set shown): remembers it with the logged [reps], but
     * only for a lift that was seen and not logged before.
     * - Logged while the weight was still engaged ([LiftAtLog.engaged], mid-lift): what [frame] holds
     *   then (the frame the log's snapshot read; for a kiosk log whose count a later engagement started
     *   after its snapshot, the frame and lift read with that count), and the reps after this log count as a newer lift
     *   ([liftSeq] moves on, and a release counts only the reps after this log: [consumedReps]). Only when the lift engaged
     *   at the snapshot was the logged lifter's on the logged exercise ([LiftAtLog.lifterId],
     *   [LiftAtLog.exerciseId]): a phone log for exercise X while Y was in hand on the kiosk, which
     *   the kiosk then switched to X during the save, remembers nothing (the frame is Y's), and
     *   leaves Y's lift number and count alone, since that lift was not the one logged.
     * - Logged after its release: the lift as captured at the release ([lastReleasedLift]), for the
     *   same lifter and exercise only. A kiosk log passes the lift it logged as [loggedLift] instead
     *   (and [at] without its released lift), so history and memory always agree on the lift.
     * - The lift a kiosk log recorded ([loggedLift]): the one a "No reps counted" prompt recorded when
     *   it opened, or the released lift it logged ([releasedLiftForLogLocked]), also one logged with a
     *   newer lift engaged: a re-grip that has counted nothing, or one that has counted since a release
     *   auto-log took its reps (that log ends the set, so the engaged lift then counts as logged, as
     *   above, and its reps from here on as a newer lift).
     * Anything else (no engage seen, the lift already logged, or a release with nothing counted
     * followed by a count entered with the weight off) remembers nothing. Never suspends: called with
     * [logSetMutex] held, so it only notes and queues. [fullReps]: the full-weight reps among [reps]
     * for Auto-Adjust ([RememberedLift.adjustReps]); null counts all of them.
     */
    private fun rememberLoggedLocked(
        lifterId: String,
        exercise: Exercise,
        step: RoutineStep?,
        frame: TelemetryFrame,
        accessory: String?,
        reps: Int,
        at: LiftAtLog,
        loggedLift: RememberedLift?,
        setGenerationAtLog: Long,
        fullReps: Int? = null
    ): RememberedLift? {
        val engagedLiftLogged = at.engaged && at.lifterId == lifterId && at.exerciseId == exercise.id
        // Saved, whether or not this log ends the set: reps after the next re-grip never add to them
        if (setRepTracker.generation == setGenerationAtLog) setRepTracker.noteLogged()
        val lift = when {
            loggedLift != null -> loggedLift.copy(reps = reps, logged = true, adjustReps = fullReps)
            at.liftId == 0L -> null
            at.engaged && !engagedLiftLogged -> null
            at.engaged -> RememberedLift(
                lifterId = lifterId,
                exerciseId = exercise.id,
                routineTargetReps = step?.takeIf { it.exerciseId == exercise.id }?.targetReps
                    ?: at.reduced?.repsFor(lifterId, exercise.id),
                weightLb = frame.targetWeightLb,
                mode = frame.profileMode,
                modifierPct = frame.modifierPct,
                accessory = accessory ?: attachmentOwedFor(exercise),
                reps = reps,
                liftId = at.liftId,
                logged = true,
                adjustReps = fullReps,
                pausedReps = at.pausedReps
            )
            else -> at.released
                ?.takeIf { it.liftId == at.liftId && it.lifterId == lifterId && it.exerciseId == exercise.id }
                ?.copy(reps = reps, logged = true, adjustReps = fullReps)
        }?.takeIf { it.liftId != 0L && it.liftId != lastLoggedLiftId && it.lifterId == lifterId && it.exerciseId == exercise.id }
        // A lift built here (logged mid-lift) gets its Auto-Adjust fields now; a released or prompted one has them
        val noted = lift?.let {
            val fields = if (at.engaged && loggedLift == null) withAutoFieldsLocked(it, step, _uiStateFlow.value) else it
            rememberLocked(withSideOneLocked(fields, step))
        }
        val liftLogged = if (at.engaged && !engagedLiftLogged) 0L else at.liftId
        lastLoggedLiftId = maxOf(lastLoggedLiftId, liftLogged, loggedLift?.liftId ?: 0L)
        // The lift in hand was logged, so whatever follows is a newer lift, also in that same
        // engagement, even when the log didn't use up the set shown (a phone log whose set ended
        // during its save: a lifter switch, Reset Reps, or a step left and come back to). A
        // re-engage since has already moved it on, and then this does nothing.
        if (engagedLiftLogged && at.liftId != 0L) {
            // The logged set ([setGenerationAtLog]) still counting, with the logged lift still in hand
            // (no re-engage since: the move on succeeded), means its reps are still held: a release
            // before that set ends or the next engage counts only the reps after them. Once the set
            // has ended (the kiosk's own log ends it inside the engine's log), the count is the next
            // set's; after a re-engage, the newer lift's: nothing is recorded.
            if (liftSeq.compareAndSet(at.liftId, at.liftId + 1) && setRepTracker.generation == setGenerationAtLog) {
                consumedReps = setRepTracker.setReps
                consumedLighterReps = AssistedRepTracker.shownLighter(setRepTracker.setReps, assistedRepTracker.lighterRepsFor(setRepTracker.generation))
                consumedRepsGeneration = setRepTracker.generation
            }
        }
        // The held set's mark ([autoSetLiftedUnread]) ends with its log, whichever lift it noted (or none)
        if (step != null && autoSetLiftedUnread[lifterId]?.step === step) {
            val mark = autoSetLiftedUnread.remove(lifterId)
            // Side 2 is lifted at the same weight, so neither side may adjust from it
            val side2 = side2Of(step)
            if (mark != null && side2 != null) autoSetLiftedUnread[lifterId] = AutoWeightMark(side2, mark.fallbackLb)
        }
        step?.let { noteSideLoggedLocked(lifterId, it, fullReps ?: reps, noted?.pausedReps ?: 0, noted?.liftId ?: 0L) }
        return noted
    }

    /**
     * Under [telemetryLock]: a set's Side 1 as logged, for Auto-Adjust to judge the set by its weaker side.
     * [goalReps]: its full reps as they count toward the rep goal ([RememberedLift.goalReps]).
     * [liftId]: 0 when its reps were entered with no lift.
     */
    private class LoggedSideOne(val sessionId: String?, val step: RoutineStep, val goalReps: Int, val liftId: Long)

    /** Which set a Side 1 began: one per lifter and set, so no other lifter's or set's log takes its place. */
    private data class SideOneKey(
        val lifterId: String, val blockIndex: Int, val itemIndex: Int, val setNumber: Int, val exerciseId: String
    )

    private fun sideOneKey(lifterId: String, step: RoutineStep) =
        SideOneKey(lifterId, step.blockIndex, step.itemIndex, step.setNumber, step.exerciseId)

    /** Guarded by [telemetryLock]. */
    private val loggedSideOnes = HashMap<SideOneKey, LoggedSideOne>()

    /** Under [telemetryLock], once a side of a set of [step] is logged: Side 1 is kept until its Side 2 is logged. */
    private fun noteSideLoggedLocked(lifterId: String, step: RoutineStep, fullReps: Int, pausedReps: Int, liftId: Long) {
        when (step.side) {
            1 -> loggedSideOnes[sideOneKey(lifterId, step)] =
                LoggedSideOne(
                    localEngine.getSessionState().activeSessionId, step,
                    RememberedLift.goalReps(fullReps, pausedReps, step.targetReps), liftId
                )
            2 -> loggedSideOnes.remove(sideOneKey(lifterId, step))
        }
    }

    /** The Side 2 step after [side1] (that step object) in the routine shown, or null. */
    private fun side2Of(side1: RoutineStep): RoutineStep? {
        if (side1.side != 1) return null
        val steps = _uiStateFlow.value.routineSteps
        val next = steps.getOrNull(steps.indexOfFirst { it === side1 } + 1)
        return next?.takeIf { PerSide.isSideSwitch(side1, it) }
    }

    /**
     * Under [telemetryLock]: [lift], logged on [step]. A set's Side 2 adjusts the AUTO weight for the whole set
     * (Side 1 never does: [RememberedLift.setUnfinished]): by the fewer full reps of its two sides (each with its
     * own pause counted, [RememberedLift.goalReps]), not at all if
     * a safety cutout counted for either, and as the exercise's first set for "First Set Only" if its Side 1 was.
     */
    private fun withSideOneLocked(lift: RememberedLift, step: RoutineStep?): RememberedLift {
        if (step?.side != 2) return lift
        val finished = lift.copy(setUnfinished = false)
        val session = localEngine.getSessionState().activeSessionId
        val side1 = loggedSideOnes[sideOneKey(lift.lifterId, step)]?.takeIf {
            it.sessionId == session && PerSide.isSideSwitch(it.step, step)
        } ?: return finished
        if (session != null) firstSetGate.continueSet(session, lift.lifterId, lift.exerciseId, side1.liftId, lift.liftId)
        return finished.copy(
            adjustReps = minOf(
                RememberedLift.goalReps(lift.adjustReps ?: lift.reps, lift.pausedReps, step.targetReps),
                side1.goalReps
            ),
            pausedReps = 0,
            safetyCutout = lift.safetyCutout || cutouts.isCutout(side1.liftId)
        )
    }

    /**
     * Under [telemetryLock], as the lifter moves from [side1] to its [side2] by hand: an AUTO weight still being
     * read for Side 1 loads on Side 2 instead, and a set lifted at the lowest meanwhile still adjusts nothing.
     */
    private fun carryAutoWeightToSide2Locked(side1: RoutineStep, side2: RoutineStep) {
        val held = autoWeightHolds.filter { it.step === side1 }
        autoWeightHolds.removeAll(held)
        held.forEach { autoWeightHolds += AutoWeightHeld(it.userId, side2, it.lifterChangeSeq) }
        autoSetLiftedUnread.filterValues { it.step === side1 }.forEach { (lifterId, mark) ->
            autoSetLiftedUnread[lifterId] = AutoWeightMark(side2, mark.fallbackLb)
        }
    }

    /**
     * The weight each lifter last entered on a "Done off the Tonal" prompt, per exercise ([offTonalKey]), to prefill
     * the next one. In memory: after a restart the newest set they logged of it stands for it
     * ([LocalWorkoutEngine.lastSetWeightLb]). Guarded by [telemetryLock].
     */
    private val offTonalLastWeightLb = HashMap<String, Double>()

    private fun offTonalKey(lifterId: String, exerciseId: String) = "$lifterId|$exerciseId"

    /** For tests: forgets this run's "Done off the Tonal" entries, as a kiosk restart does. */
    internal fun forgetOffTonalEntriesForTest() = synchronized(telemetryLock) { offTonalLastWeightLb.clear() }

    /**
     * Under [telemetryLock]: the "Done off the Tonal" prompt for [lifterId]'s set of [exercise] ([step] in a routine):
     * prefilled with the weight they last entered for it (this run's entry, else [lastLoggedLb], the weight of the
     * newest set they logged of it, read before the lock), else the routine step's own weight (not an AUTO step's
     * placeholder while Auto-Adjust is on, [OffTonal.stepWeightToPickUp]), else their best on it. Nothing from the
     * motor counts (its lowest weight is no weight anybody picked up): with none of these the weight is asked for
     * with nothing prefilled (null), except on a Bodyweight move, which doesn't ask and logs the lowest weight a set
     * can be logged at.
     */
    private fun offTonalEntryLocked(
        lifterId: String,
        exercise: Exercise,
        step: RoutineStep?,
        lastLoggedLb: Double?
    ): KioskEffect.OffTonalEntry {
        val ui = _uiStateFlow.value
        val stepWeight = step?.takeIf { it.exerciseId == exercise.id }?.let { OffTonal.stepWeightToPickUp(it, autoAdjustKnownOrNull(lifterId)) }
        val best = ui.prs.takeIf { ui.prsUserId == lifterId }?.firstOrNull { it.exerciseId == exercise.id }?.maxWeightLb
        val known = offTonalLastWeightLb[offTonalKey(lifterId, exercise.id)]
            ?: lastLoggedLb?.takeIf { it > 0.0 }
            ?: stepWeight
            ?: best?.takeIf { it > 0.0 }
        val bodyweight = attachmentOwedFor(exercise, ui).equals(Accessories.BODYWEIGHT, ignoreCase = true)
        val weightLb = known?.coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB) ?: Units.MIN_WEIGHT_LB.takeIf { bodyweight }
        return KioskEffect.OffTonalEntry(weightLb, ui.activeUnit, askWeight = !bodyweight)
    }

    /**
     * The lift a "No reps counted" prompt asks about, recorded as it opens: with the weight still
     * engaged at the tap (the prompt releases it), what was in hand then, with the attachment the kiosk
     * had on the motor. Asked again after a Cancel for that same lift (the weight off by now, nothing
     * newer engaged): the first prompt's record. Otherwise null: nothing is remembered for the count.
     */
    private fun promptLift(
        lifterId: String,
        exercise: Exercise,
        step: RoutineStep?,
        telemetry: TelemetryFrame,
        at: LiftAtLog,
        setKey: String,
        claim: SetClaim
    ): RememberedLift? = synchronized(telemetryLock) {
        if (at.liftId == 0L || at.liftId == lastLoggedLiftId) return@synchronized null
        if (at.engaged) {
            return@synchronized withAutoFieldsLocked(RememberedLift(
                lifterId = lifterId,
                exerciseId = exercise.id,
                routineTargetReps = step?.takeIf { it.exerciseId == exercise.id }?.targetReps
                    ?: at.reduced?.repsFor(lifterId, exercise.id),
                weightLb = telemetry.targetWeightLb,
                mode = telemetry.profileMode,
                modifierPct = telemetry.modifierPct,
                accessory = at.accessory ?: attachmentOwedFor(exercise),
                reps = 0,
                liftId = at.liftId,
                logged = true
            ), step, _uiStateFlow.value)
        }
        val prev = repConfirmTarget
        prev?.lift?.takeIf {
            prev.setKey == setKey && prev.claim == claim && it.liftId == at.liftId &&
                it.lifterId == lifterId && it.exerciseId == exercise.id
        }
    }

    /**
     * Under [telemetryLock], once a set of the routine [step] is saved, after [rememberLoggedLocked] (and, for a
     * Companion's AUTO step, after [rememberCompanionAutoLocked], so a lift it remembers is admitted first): an AUTO
     * step's set is its exercise's first logged one for "First Set Only" even with no lift noted for it (reps
     * entered with nothing counted, or nothing lifted on the kiosk), unless one is recorded already. The same
     * session as [firstSetGatedLocked].
     */
    private fun noteFirstSetLoggedLocked(lifterId: String, exerciseId: String, step: RoutineStep?) {
        if (step == null || step.exerciseId != exerciseId || !step.progressionEligible || !autoAdjustKnownFor(lifterId)) return
        val session = localEngine.getSessionState().activeSessionId ?: return
        firstSetGate.noteLoggedWithoutLift(session, lifterId, exerciseId)
    }

    /**
     * Under [telemetryLock]: [lift] as Auto-Adjust "First Set Only" lets it adjust ([AutoAdjustFirstSetGate]),
     * in the active workout session. One it may not is an AUTO lift no more: it saves no AUTO weight and
     * tells of no change, and its attachment is still remembered. Outside a session nothing is held back.
     * The local engine's session, not the screen's copy: in server sync that flips between the server's
     * and the engine's id within one workout, which would look like a new workout.
     */
    private fun firstSetGatedLocked(lift: RememberedLift): RememberedLift {
        if (!lift.autoStep) return lift
        val session = localEngine.getSessionState().activeSessionId ?: return lift
        val firstSetOnly = prefs.isAutoAdjustFirstSetOnly(lift.lifterId)
        return if (firstSetGate.admit(session, lift.lifterId, lift.exerciseId, lift.liftId, lift.logged, firstSetOnly)) {
            lift
        } else {
            lift.copy(autoStep = false)
        }
    }

    /**
     * Under [telemetryLock]: notes [lift] in the in-memory cache (so a pick right after it already
     * resolves with it) and queues its save, in that order and in one block, so the queue order is the
     * order the lifts were decided in. What is noted is what "First Set Only" lets adjust ([firstSetGatedLocked]).
     */
    private fun rememberLocked(lift: RememberedLift): RememberedLift {
        // A cutout already reported for this lift: remembered, never adjusted
        val noted = if (lift.autoStep && !lift.safetyCutout && cutouts.isCutout(lift.liftId)) lift.copy(safetyCutout = true) else lift
        val gated = firstSetGatedLocked(noted)
        if (gated.autoStep) lastAutoLift = gated
        if (rememberedCache.note(gated)) publishRememberedAccessoriesLocked()
        rememberSaves.enqueue(gated)
        // A release's lift is logged later from what this returns ([lastReleasedLift]), and the gate decides
        // again for that log: so a raw save returns the lift before the gate, or the first set could never adjust
        return if (noted.logged) gated else noted
    }

    /** [userId]'s Auto-Adjust setting as known in memory: a toggle still being saved, else the last read or save. */
    private fun autoAdjustKnownFor(userId: String): Boolean = autoAdjustKnownOrNull(userId) ?: false

    /**
     * Copies [userId]'s Auto-Adjust setting as the loads see it ([autoAdjustKnownOrNull]) into
     * [KioskUiState.autoAdjustSettingByUser], after each change to it: so a read that lands after a lifter switch
     * always publishes a new UI state, even when it matches the previous lifter's [KioskUiState.autoAdjustWeights].
     * Read inside the update, so the last change's copy wins.
     */
    private fun publishAutoAdjustSetting(userId: String) {
        _uiStateFlow.update {
            val setting = autoAdjustKnownOrNull(userId)
            when {
                it.autoAdjustSettingByUser[userId] == setting -> it
                setting == null -> it.copy(autoAdjustSettingByUser = it.autoAdjustSettingByUser - userId)
                else -> it.copy(autoAdjustSettingByUser = it.autoAdjustSettingByUser + (userId to setting))
            }
        }
    }

    /** As [autoAdjustKnownFor], but null while [userId]'s setting hasn't been read or toggled in memory yet. */
    private fun autoAdjustKnownOrNull(userId: String): Boolean? =
        autoAdjustDesired[userId]?.enabled ?: autoAdjustKnown[userId]

    /**
     * Under [telemetryLock]: [lift] with its Auto-Adjust fields, for the routine [step] it was lifted on (the
     * step shown, for that exercise and rep goal): whether it was an AUTO step for a lifter with Auto-Adjust
     * ON, the step's own mode and modifier, and the lifter's display unit.
     */
    private fun withAutoFieldsLocked(lift: RememberedLift, step: RoutineStep?, ui: KioskUiState): RememberedLift {
        val s = step?.takeIf { it.exerciseId == lift.exerciseId && it.targetReps == lift.routineTargetReps }
            ?: return lift
        return lift.copy(
            autoStep = s.progressionEligible && autoAdjustKnownFor(lift.lifterId) && autoBaseKnownLocked(lift, s),
            stepMode = s.mode,
            stepModifierPct = s.modifierPct,
            unit = ui.activeUnit,
            maxLb = ui.weightLimits.maxLb,
            setUnfinished = s.side != null
        )
    }

    /**
     * Under [telemetryLock] (in memory, so step loads can call it where they send): the weight a
     * routine [step] loads for [userId]. Imported program loads use personal weights even with progression off.
     * A fixed step loads its typed weight, or the one the lifter changed it to on another set planned the same
     * ("Keep Weight Changes", [WeightCarry]); an AUTO step for a lifter with
     * Auto-Adjust ON their remembered weight at its rep goal, else a first-time weight from their PRs ([prs],
     * else the records shown if they are [userId]'s). See [ExerciseSettingsPolicy.routineStepWeightLb]. Before the
     * lifter's Auto-Adjust setting is known, or (with it ON and nothing remembered in memory) the saved weights or
     * their records are read, an AUTO step loads the lowest weight and is held until they are
     * ([autoWeightUnreadLocked]).
     */
    private fun routineStepWeightLocked(userId: String?, step: RoutineStep, prs: List<PersonalRecord>? = null): Double {
        if (userId == null) return step.targetWeightLb
        carriedWeightLocked(userId, step)?.let { return it }
        if (!step.autoWeight) return step.targetWeightLb
        // The setting and the records read once, for the check and the weight alike: a toggle doesn't take
        // telemetryLock, so a second read could find ON where the check found OFF. Only [userId]'s own records: right
        // after a lifter switch the shown records can still be the previous lifter's.
        val setting = autoAdjustKnownOrNull(userId)
        val records = prs ?: shownRecordsOf(userId)
        // Their Auto-Adjust setting, or (ON, nothing remembered here) the saved weights or their records, not read yet:
        // the step's own weight, a first-time one, or one from no records can each be heavier than their saved one
        if (setting == null || autoWeightUnknownLocked(userId, step.exerciseId, step.targetReps, setting, records, step.programLoadPct != null)) {
            return autoWeightUnreadLocked(userId, step)
        }
        val remembered = rememberedCache.routineAuto(userId, step.exerciseId, step.targetReps)
            ?: if (step.programLoadPct != null) rememberedCache.freeLift(userId, step.exerciseId) else null
        val pr = records?.firstOrNull { it.exerciseId == step.exerciseId }
        return ExerciseSettingsPolicy.routineStepWeightLb(
            step, remembered, setting, pr?.maxWeightLb?.takeIf { it > 0.0 }, pr?.oneRepMaxEst?.takeIf { it > 0.0 }
        )
    }

    /** [userId]'s records if the records shown are theirs, else null. */
    private fun shownRecordsOf(userId: String): List<PersonalRecord>? {
        val ui = _uiStateFlow.value
        return ui.prs.takeIf { ui.prsUserId == userId }
    }

    /** A Companion's AUTO routine step ([applyRemoteAutoStepLoad]): its exercise and rep goal. */
    class RemoteAutoStep(val exerciseId: String, val targetReps: Int, val programLoadPct: Double? = null)

    /**
     * A Companion's step load for an AUTO routine step (`step_load` with `"auto": true`) for [userId]: as
     * [applyRemoteStepLoad], with the weight the kiosk's own Next loads for that step
     * ([remoteAutoStepWeightLocked]), clamped as any step load's weight; [stepWeightLb], the step's own weight, only
     * with Auto-Adjust OFF. It never loads the step's own weight in place of one the kiosk can't work out. Under
     * [telemetryLock], so the lifter shown can't change in between. A load [applyRemoteStepLoad] would answer
     * before it looks at the weight gets that answer here, from these checks: the kiosk locked (`LOCKED`), no motor
     * link (`NO_MOTOR`), a lifter not shown (`USER_CHANGED`), an experimental mode while those modes are off
     * (`INVALID`, [StepLoadStatus.MESSAGE_EXPERIMENTAL_MODES_OFF]). It is never handed on with no weight: the kiosk
     * lock and the motor link change without [telemetryLock], so a second look in [applyRemoteStepLoad] could pass
     * (an unlock, a daemon reconnect) and load the attachment alone, answered `sent`, on the last weight. One whose
     * weight isn't known yet is refused (`AUTO_UNKNOWN`), sending nothing.
     */
    fun applyRemoteAutoStepLoad(
        id: String,
        accessory: String?,
        auto: RemoteAutoStep,
        stepWeightLb: Double,
        profileMode: String?,
        modifierPct: Int?,
        userId: String,
        sessionId: String? = null,
        reply: (StepLoadStatus) -> Unit
    ) {
        fun status(state: String, reason: String) = StepLoadStatus(id, state, reason, StepLoadStatus.reasonMessage(reason))
        synchronized(telemetryLock) {
            if (sessionId != null && sessionId != localEngine.getSessionState().activeSessionId) {
                val reason = StepLoadStatus.REASON_SESSION_CHANGED
                reply(StepLoadStatus(id, StepLoadStatus.DROPPED, reason, StepLoadStatus.reasonMessage(reason)))
                return
            }
            // As applyRemoteStepLoad answers them, in its order. Answered as found here: the lock and the link
            // change without telemetryLock, so a second look could disagree.
            val early = when {
                _uiStateFlow.value.authRequired -> status(StepLoadStatus.REFUSED, StepLoadStatus.REASON_LOCKED)
                localDaemon.currentSocket() == null && !canSendMotorViaServer() ->
                    status(StepLoadStatus.REFUSED, StepLoadStatus.REASON_NO_MOTOR)
                userId != activeLifterKey() -> status(StepLoadStatus.DROPPED, StepLoadStatus.REASON_USER_CHANGED)
                // An experimental mode while they are off: refused whole, with what to change, before any AUTO weight
                // is worked out (and before it counts as the lifter's takeover), as applyRemoteStepLoad refuses it
                Units.isExperimentalMode(profileMode ?: _telemetryFlow.value.profileMode) &&
                    !prefs.experimentalModesEnabled -> StepLoadStatus(
                    id, StepLoadStatus.REFUSED, StepLoadStatus.REASON_INVALID,
                    StepLoadStatus.MESSAGE_EXPERIMENTAL_MODES_OFF
                )
                else -> null
            }
            afterRemoteAutoStepCheckForTest?.invoke()
            if (early != null) {
                // A refusal still asks for a newer step (it ends the step load held); a drop for another lifter
                // doesn't, as in applyRemoteStepLoad.
                if (early.state == StepLoadStatus.REFUSED) refuseRemoteStepLoad(early, reply) else reply(early)
                return
            }
            // The lifter's own step from a Companion, as in applyRemoteStepLoad: a launch restore still waiting never
            // loads over it, also when its AUTO weight isn't known yet and it is refused below. Not a weight change
            // ([noteLifterWeightChange]): a refusal loads nothing, and the load handed on notes its own.
            noteLifterTookOverLaunchRestore()
            val weightLb = remoteAutoStepWeightLocked(userId, auto, stepWeightLb, profileMode, modifierPct)
                ?: return refuseRemoteStepLoad(status(StepLoadStatus.REFUSED, StepLoadStatus.REASON_AUTO_UNKNOWN), reply)
            // Within what a step can hold: applyRemoteStepLoad caps it to the motor's range and keeps the weight asked.
            applyRemoteStepLoad(id, accessory, WeightLimits.DEFAULT.clamp(weightLb), profileMode, modifierPct, userId, sessionId, auto = auto, reply = reply)
        }
    }

    /**
     * Tests only: runs in [applyRemoteAutoStepLoad] under [telemetryLock], after its lock, motor-link, lifter and
     * experimental-mode checks and before it answers or loads, so a test can change what those checks read in between.
     */
    @Volatile
    internal var afterRemoteAutoStepCheckForTest: (() -> Unit)? = null

    /**
     * Under [telemetryLock]: what the kiosk's own Next loads for [userId] on [auto] (as [routineStepWeightLocked]:
     * their remembered AUTO weight at its rep goal, else a first-time weight from their records, else
     * [AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB]; [stepWeightLb] with Auto-Adjust OFF), or null while that can't be
     * known: their Auto-Adjust setting not read yet, or, with it ON and nothing remembered at that rep goal in memory,
     * the saved weights not read yet ([RememberedSettingsCache.isRead]: the read is retried) or their records not the
     * ones shown. In memory, for the lifter shown (a remote start's [refreshAppState] reads both
     * before it answers). The setting, the remembered weight and the records are each read once, so the check and the
     * weight never disagree (a toggle doesn't take [telemetryLock]).
     */
    private fun remoteAutoStepWeightLocked(
        userId: String,
        auto: RemoteAutoStep,
        stepWeightLb: Double,
        profileMode: String?,
        modifierPct: Int?
    ): Double? {
        val on = autoAdjustKnownOrNull(userId) ?: run {
            // Refused for now; read by the retries, so a later load can use it
            if (autoReadsWanted.add(userId)) autoWaitSeq++
            retryRememberedReadLocked()
            return null
        }
        val personalize = on || auto.programLoadPct != null
        val remembered = rememberedCache.routineAuto(userId, auto.exerciseId, auto.targetReps)
            ?: if (auto.programLoadPct != null && rememberedCache.isRead()) rememberedCache.freeLift(userId, auto.exerciseId) else null
        // Saved weights not read yet: none here doesn't mean none is saved, and a first-time weight can be heavier
        if (personalize && remembered == null && !rememberedCache.isRead()) {
            retryRememberedReadLocked()
            return null
        }
        val prs = shownRecordsOf(userId)
        if (personalize && remembered == null && prs == null) {
            // Refused for now; their records read by the retries, so a later load can use them
            if (autoReadsWanted.add(userId)) autoWaitSeq++
            retryRememberedReadLocked()
            return null
        }
        val pr = prs?.firstOrNull { it.exerciseId == auto.exerciseId }
        val step = RoutineStep(
            blockIndex = 0, blockType = "STRAIGHT_SET", itemIndex = 0, exerciseId = auto.exerciseId, setNumber = 1,
            totalSetsInItem = 1, targetReps = auto.targetReps, targetWeightLb = stepWeightLb,
            mode = profileMode ?: _telemetryFlow.value.profileMode, modifierPct = modifierPct ?: _telemetryFlow.value.modifierPct,
            restSeconds = 0, autoWeight = true, programLoadPct = auto.programLoadPct
        )
        return ExerciseSettingsPolicy.routineStepWeightLb(
            step, remembered, on, pr?.maxWeightLb?.takeIf { it > 0.0 }, pr?.oneRepMaxEst?.takeIf { it > 0.0 }
        )
    }

    /**
     * [routineStepWeightLocked] for a lifter who may not be the one shown (a Work-In partner): their
     * Auto-Adjust setting and, for an AUTO step with it ON, their own records are read first, as a
     * workout start does for its lifter. Never suspends under [telemetryLock].
     */
    private suspend fun routineStepWeightFor(userId: String, step: RoutineStep, onHeld: () -> Unit = {}): Double {
        if (!step.autoWeight) return step.targetWeightLb
        val prs = if (autoAdjustFor(userId) || step.programLoadPct != null) runCatchingCancellable { localEngine.getPrs(userId) }.getOrNull() else null
        return synchronized(telemetryLock) {
            routineStepWeightLocked(userId, step, prs).also {
                // Held at the lowest ([autoWeightUnreadLocked]) for a step not shown yet: dropped by a read or a read
                // retry before it shows (a logged set's own read of their records lands first), else kept till then
                if (autoWeightHolds.any { held -> held.isFor(userId, step) }) onHeld()
            }
        }
    }

    /**
     * Under [telemetryLock], as a Work-In partner's next step shows: its AUTO weight for them was held at the lowest
     * when the set was logged ([routineStepWeightFor]), before the step showed, and a read or a read retry since has
     * normally dropped that hold (the log's own read of their records after the save lands first, unless it fails);
     * one still kept is replaced here. Held again as the solo path's is, for the step shown: it loads once known,
     * through [loadAutoWeightHeldLocked] and its checks (the weight off, no reps, not set by hand since), or ends as
     * unreadable with the step's mark. Known already, it loads now for the lifter the engine has active, [userId],
     * though the screen may still show the one before (its session mirror lags the rotation): the advance's own load
     * went out for them the same way. Until it loads, the step is marked ([autoSetLiftedUnread]), so a set lifted at
     * the lowest weight meanwhile adjusts nothing, nor does one lifted there once a switch to another lifter and back
     * has dropped the hold.
     */
    private fun holdPartnerAutoStepLocked(userId: String, step: RoutineStep) {
        autoSetLiftedUnread[userId] = AutoWeightMark(step, _uiStateFlow.value.weightLimits.minLb)
        // Made afresh: a hold kept since the log (its read of their records failed) would count a weight set by hand
        // on the step before, between the log and the advance, against it
        autoWeightHolds.removeAll { it.isFor(userId, step) }
        if (autoWeightUnknownLocked(userId, step.exerciseId, step.targetReps, program = step.programLoadPct != null)) {
            autoWeightUnreadLocked(userId, step)
            return
        }
        autoWeightHolds += AutoWeightHeld(userId, step, lifterWeightChangeSeq.get())
        loadAutoWeightHeldLocked(engineLifter = userId.takeIf { it == activeLifterKey() })
    }

    /**
     * After a set is logged: tells the lifter how Auto-Adjust changed their weight for [lift] (an AUTO step),
     * as "Next set" when the next set loads it ([nextStep], the same lifter next), else naming the exercise.
     * [noRotation] is false when a Work-In rotation moves on to a partner. The same lifter is next only if no
     * rotation does and the lifter shown is still the one who lifted: one picked by hand while the set saved
     * loads their own weight next, so the change is named for the lifter it belongs to.
     */
    private fun announceWeightChange(lift: RememberedLift?, nextStep: RoutineStep?, noRotation: Boolean, exerciseName: String) {
        val change = lift?.autoStepOutcome()?.change ?: return
        val sameLifterNext = noRotation && _uiStateFlow.value.activeUser?.id == lift.lifterId
        val loadsNext = ExerciseSettingsPolicy.nextSetLoadsSavedWeight(
            nextStep, lift.exerciseId, lift.routineTargetReps, lift.stepMode, lift.stepModifierPct, sameLifterNext
        )
        val lifterName = if (sameLifterNext) null else _uiStateFlow.value.users.firstOrNull { it.id == lift.lifterId }?.name
        _effectsFlow.tryEmit(
            KioskEffect.ShowMessage(
                ExerciseSettingsPolicy.changeMessage(
                    change, lift.unit, exerciseName, loadsNext, lifterName,
                    barTotal = BarWeight.isBarMove(lift.exerciseId, _uiStateFlow.value.exercises)
                )
            )
        )
    }

    /** Under [telemetryLock]: [KioskUiState.rememberedAccessories] follows the cache. */
    private fun publishRememberedAccessoriesLocked() {
        val map = rememberedCache.attachments()
        _uiStateFlow.update { if (it.rememberedAccessories == map) it else it.copy(rememberedAccessories = map) }
    }

    /**
     * The save queue's work for one lift: its Free Lift row (a Free Lift lift) and its attachment row,
     * each only while no newer lift saved that scope ([savedLifts]). Fail-soft.
     */
    private suspend fun saveRememberedLift(lift: RememberedLift) {
        lift.freeLiftPref()?.let { saveIfNewest(lift, it) }
        lift.autoStepOutcome()?.let { saveIfNewest(lift, it.pref) }
        lift.attachmentPref()?.let { saveIfNewest(lift, it) }
    }

    private suspend fun saveIfNewest(lift: RememberedLift, pref: ExercisePref) {
        if (!savedLifts.isCurrent(lift.lifterId, lift.exerciseId, pref.scope, lift.liftId, lift.logged)) return
        runCatchingCancellable {
            beforeRememberedSaveForTest?.invoke(pref)
            localEngine.saveExercisePref(pref)
        }
            .onSuccess {
                savedLifts.record(lift.lifterId, lift.exerciseId, pref.scope, lift.liftId, lift.logged)
                synchronized(telemetryLock) { rememberedCache.markSaved(lift.lifterId, lift.exerciseId, pref.scope, lift.liftId, lift.logged) }
            }
            .onFailure {
                // The database keeps an older row: a reload must not put it back over the note
                synchronized(telemetryLock) { rememberedCache.markUnsaved(lift.lifterId, lift.exerciseId, pref.scope) }
                runCatching { android.util.Log.w("SwonalRepo", "Saving remembered settings failed", it) }
            }
    }

    /**
     * Reads every lifter's remembered settings into the in-memory cache ([rememberedCache]). The
     * version first, then the queued saves: a lift noted before that point has its save queued already,
     * so it is in the database read below; one noted after it is kept over what is read. If the saves
     * don't finish in time, the cache is kept as it is rather than reloaded without them. A read that lands
     * loads an AUTO weight held for it ([loadAutoWeightHeldLocked]).
     */
    private suspend fun loadRememberedSettings() {
        val versionAtRead = synchronized(telemetryLock) { rememberedCache.version() }
        withTimeoutOrNull(rememberedReloadWaitMsForTest ?: REMEMBERED_RELOAD_WAIT_MS) {
            whileRememberedSavesAwaitedForTest?.invoke()
            rememberSaves.awaitAll()
            true
        } ?: return
        runCatchingCancellable {
            beforeRememberedReadForTest?.invoke()
            localEngine.listExercisePrefs()
        }.onSuccess { prefs ->
            synchronized(telemetryLock) {
                rememberedCache.reload(prefs, versionAtRead)
                publishRememberedAccessoriesLocked()
                loadAutoWeightHeldLocked()
            }
        }
    }

    /**
     * Under [telemetryLock]: whether [lift], on the AUTO [step], may adjust its lifter's AUTO weight. Not while their
     * saved weight at its rep goal is unknown (not read yet, nothing noted this run), nor while that step is held for
     * them ([autoWeightHolds]: also when it waits only for their records), nor for a lift of a held step's set made at
     * the lowest weight it started at ([autoSetLiftedUnread]): adjusted from it, it would replace their saved weight
     * with one they never had. The lift is still remembered, as a routine lift is.
     */
    private fun autoBaseKnownLocked(lift: RememberedLift, step: RoutineStep): Boolean {
        if (autoWeightHolds.any { it.isFor(lift.lifterId, step) }) return false
        val mark = autoSetLiftedUnread[lift.lifterId]
        if (mark != null && mark.step === step && lift.weightLb <= mark.fallbackLb) return false
        return rememberedCache.isRead() ||
            rememberedCache.routineAuto(lift.lifterId, step.exerciseId, step.targetReps) != null
    }

    /**
     * A held AUTO step's set ([step], the occurrence [AutoWeightHeld] names), once its load ran, whatever came of it
     * (sent, refused, not sent) or nothing could read its weight: its lifts at [fallbackLb], the lowest weight it was
     * held at (no limit for a set logged while held: [dropHeldLoadOfLoggedSetLocked]), adjust nothing
     * ([autoBaseKnownLocked]). So a load the daemon refused after a socket took it, or one
     * that never reached the motor, can't let a set lifted at the lowest replace the saved weight; one lifted at the
     * weight that did load adjusts as any. [fallbackLb] is only that comparison's threshold, never a weight to send or
     * save.
     */
    private class AutoWeightMark(val step: RoutineStep, val fallbackLb: Double)

    /**
     * Each lifter's [AutoWeightMark], so another lifter's held step doesn't end it. Ended by that set's log
     * ([rememberLoggedLocked], whatever lift it notes: its release, a prompt's, or none), that lifter's next mark, or
     * [stop]; not when a step's weight is worked out, since a change refused under load (the set still to finish)
     * does that too, unless its held load works it out at the lowest ([loadAutoWeightHeldLocked]): lifted there, the
     * set is lifted at its own weight. Bound to the step occurrence, so it never reaches another set or a later run.
     * Under [telemetryLock].
     */
    private val autoSetLiftedUnread = mutableMapOf<String, AutoWeightMark>()

    /**
     * One AUTO routine step occurrence ([step], one set of it in one routine run: the step object itself, as the
     * run's [KioskUiState.routineSteps] holds it, so the next set at the same exercise and rep goal, or the same set
     * in a later run, is another) whose weight [autoWeightUnreadLocked] held at the lowest for [userId], with
     * [lifterWeightChangeSeq] when it was held for that occurrence, so a weight the lifter set by hand on it since is
     * never replaced (one set on the step before doesn't count). Under [telemetryLock].
     */
    private class AutoWeightHeld(val userId: String, val step: RoutineStep, val lifterChangeSeq: Long) {
        val exerciseId: String get() = step.exerciseId
        val targetReps: Int get() = step.targetReps

        /** Whether [other], for [userId], is this hold's step occurrence. */
        fun isFor(userId: String, other: RoutineStep): Boolean = userId == this.userId && other === step

        fun mark(fallbackLb: Double) = AutoWeightMark(step, fallbackLb)
    }

    /**
     * The holds: at most the step shown's, and one for the step a change is working out (it becomes the shown one's
     * if the change commits). A hold of a step no longer shown never loads, and is dropped. Under [telemetryLock].
     */
    private val autoWeightHolds = mutableListOf<AutoWeightHeld>()

    /**
     * Lifters whose Auto-Adjust setting, or records, a Companion's AUTO step load found unknown
     * ([remoteAutoStepWeightLocked]): the retries read them, so a later load can use them. Under [telemetryLock].
     */
    private val autoReadsWanted = mutableSetOf<String>()

    /**
     * Bumped whenever something new waits on the retries (a hold, a Companion's wanted read), so a run that has made
     * its last reads starts another instead of giving up on it. Under [telemetryLock].
     */
    private var autoWaitSeq = 0L

    /** The step occurrence the lifter was last told is held ([AUTO_WEIGHT_STILL_READING]). Under [telemetryLock]. */
    private var autoWeightAnnounced: RoutineStep? = null

    /** The retries [retryRememberedReadLocked] runs, while they run. Under [telemetryLock]. */
    private var rememberedReadRetry: Job? = null

    /**
     * Under [telemetryLock]: what [routineStepWeightLocked] loads on an AUTO [step] for [userId] while it can't be
     * worked out yet ([autoWeightUnknownLocked]: their Auto-Adjust setting, or with it ON and nothing remembered at
     * its rep goal in memory, the saved weights or their records): the lowest weight. Their saved weight may be
     * lighter than a first-time weight, than the step's own, and than the weight now (the step before may be another
     * exercise), so none of those is loaded. The lifter is told (once for each step occurrence held), the reads are
     * retried, and the weight loads once it is known ([loadAutoWeightHeldLocked]).
     */
    private fun autoWeightUnreadLocked(userId: String, step: RoutineStep): Double {
        // Holds of steps not shown never load: dropped. This step's, if it isn't shown yet (a change working it out),
        // is made again: a weight set by hand on the step before doesn't count against it.
        autoWeightHolds.removeAll { !heldStepShownLocked(it) }
        if (autoWeightHolds.none { it.isFor(userId, step) }) {
            autoWeightHolds += AutoWeightHeld(userId, step, lifterWeightChangeSeq.get())
            autoWaitSeq++
            // Told once for each step occurrence, also when its hold is made again
            if (autoWeightAnnounced !== step && !_uiStateFlow.value.authRequired) {
                autoWeightAnnounced = step
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(AUTO_WEIGHT_STILL_READING))
            }
        }
        retryRememberedReadLocked()
        return _uiStateFlow.value.weightLimits.minLb
    }

    /**
     * Under [telemetryLock]: whether [routineStepWeightLocked] can't work out [userId]'s weight on the AUTO step for
     * [exerciseId] at [targetReps] yet: their Auto-Adjust setting ([setting]) unknown; or ON with nothing remembered
     * there in memory and the saved weights unread, or (read) their [records] not read for a first-time weight. The
     * caller that goes on to work out the weight passes the [setting] and [records] it uses, read once.
     */
    private fun autoWeightUnknownLocked(
        userId: String,
        exerciseId: String,
        targetReps: Int,
        setting: Boolean? = autoAdjustKnownOrNull(userId),
        records: List<PersonalRecord>? = shownRecordsOf(userId),
        program: Boolean = false
    ): Boolean {
        val on = setting ?: return true
        if ((!on && !program) || rememberedCache.routineAuto(userId, exerciseId, targetReps) != null) return false
        if (!rememberedCache.isRead()) return true
        if (program && rememberedCache.freeLift(userId, exerciseId) != null) return false
        // A first-time weight: from their records, never from none while theirs aren't read
        return records == null
    }

    /**
     * [userId]'s Auto-Adjust setting or records are known now: an AUTO step held for them loads
     * ([loadAutoWeightHeldLocked]).
     */
    private fun loadAutoWeightHeldFor(userId: String) = synchronized(telemetryLock) {
        if (autoWeightHolds.any { it.userId == userId }) loadAutoWeightHeldLocked()
    }

    /** [userId]'s records, as a lifter switch's refresh and the retries read them. */
    private suspend fun readPrs(userId: String): List<PersonalRecord> {
        beforePrsReadForTest?.invoke()
        return localEngine.getPrs(userId)
    }

    /** Tests only: runs in [readPrs] before its database read (a throw fails the read). */
    @Volatile
    internal var beforePrsReadForTest: (suspend () -> Unit)? = null

    /** Shows [prs] as [userId]'s records if they are still the lifter shown; an AUTO step held for them loads. */
    private fun publishPrs(userId: String, prs: List<PersonalRecord>) {
        _uiStateFlow.update { if (it.activeUser?.id == userId) it.copy(prs = prs, prsUserId = userId) else it }
        loadAutoWeightHeldFor(userId)
    }

    /**
     * Under [telemetryLock]: reads again, a few times further apart each, what a held AUTO step or a Companion's AUTO
     * step load waits for: the saved remembered settings until one read lands ([RememberedSettingsCache.isRead]; a
     * failed read, or one that gave up waiting for queued saves, isn't left for the next refresh alone), a lifter's
     * Auto-Adjust setting until it is known (published as a refresh's is, [publishAutoAdjustFor]), and the records
     * of the lifter whose held step waits for them. One run at a time; a run ends in the same locked section that
     * finds nothing left, so a hold made after it starts another. Each read of the saved settings can also wait up
     * to [REMEMBERED_RELOAD_WAIT_MS] for queued saves. If what the step shown waits for never lands, its hold is let
     * go (the lifter told to set the weight): a refresh's read much later doesn't load it under them.
     */
    private fun retryRememberedReadLocked() {
        if (rememberedReadRetry?.isActive == true) return
        rememberedReadRetry = scope.launch {
            val self = coroutineContext[Job]
            // autoWaitSeq when this run last decided what to read
            var planned = -1L
            // The lifter whose records this run reads, and the attempt it began reading them on
            var recordsReadFrom: Pair<String, Int>? = null
            repeat(RememberedSettingsCache.READ_RETRIES) { attempt ->
                delay((rememberedReadRetryMsForTest ?: RememberedSettingsCache.READ_RETRY_MS) shl attempt)
                val reads = synchronized(telemetryLock) {
                    planned = autoWaitSeq
                    // A hold made just after what it waited for became known (nothing came to load it): loaded here
                    loadAutoWeightHeldLocked()
                    // A Companion's wanted read is done once the setting is known and, for the lifter shown, the
                    // records shown are theirs (another lifter's are read by their own switch)
                    val shownId = _uiStateFlow.value.activeUser?.id
                    autoReadsWanted.removeAll {
                        autoAdjustKnownOrNull(it) != null && (it != shownId || _uiStateFlow.value.prsUserId == it)
                    }
                    val waiting = autoWeightHolds.map { it.userId } + autoReadsWanted
                    val settings = waiting.filter { autoAdjustKnownOrNull(it) == null }.toSet()
                    val prsFor = recordsAwaitedLocked()
                    if (prsFor != null && recordsReadFrom?.first != prsFor) recordsReadFrom = prsFor to attempt
                    val cacheUnread = !rememberedCache.isRead()
                    if (!cacheUnread && settings.isEmpty() && prsFor == null) {
                        if (rememberedReadRetry === self) rememberedReadRetry = null
                        return@launch
                    }
                    Triple(cacheUnread, settings, prsFor)
                }
                if (reads.first) loadRememberedSettings()
                // A read that lands loads the held step itself
                reads.second.forEach { publishAutoAdjustFor(it) }
                reads.third?.let { uid -> runCatchingCancellable { readPrs(uid) }.onSuccess { publishPrs(uid, it) } }
            }
            synchronized(telemetryLock) {
                if (rememberedReadRetry === self) rememberedReadRetry = null
                // Something began waiting after this run's last reads: a new run reads for it, not a give-up. So do the
                // shown lifter's records if a step now waits only on them and this run didn't read them on every
                // attempt (the setting or the saved weights landed late in it, by its own read or another's): they get
                // all of a run's reads, as anything else waited on does.
                val records = recordsAwaitedLocked()
                val readFrom = recordsReadFrom
                val recordsShort = records != null && (readFrom?.first != records || readFrom.second != 0)
                if (autoWaitSeq != planned || recordsShort) {
                    retryRememberedReadLocked()
                    return@launch
                }
                autoReadsWanted.clear()
                // Loads the step shown's hold if it can be worked out by now; drops the rest
                loadAutoWeightHeldLocked()
                // One that can be worked out but is kept (the kiosk locked) loads once it is unlocked
                val held = autoWeightHolds.firstOrNull {
                    autoWeightUnknownLocked(it.userId, it.exerciseId, it.targetReps, program = it.step.programLoadPct != null)
                } ?: return@launch
                autoWeightHolds.remove(held)
                // Still unknown, with its step shown: its set may be lifted at the lowest weight, and adjusts nothing
                // even if a refresh reads what it waited for before its log
                autoSetLiftedUnread[held.userId] = held.mark(_uiStateFlow.value.weightLimits.minLb)
                if (!_uiStateFlow.value.authRequired) {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(AUTO_WEIGHT_UNREADABLE))
                }
            }
        }
    }

    /**
     * Under [telemetryLock]: the lifter shown, if a held AUTO step or a Companion's wanted read of theirs now waits
     * only on their records (their setting known, the saved weights read, the records shown not theirs), else null.
     */
    private fun recordsAwaitedLocked(): String? {
        val shownId = _uiStateFlow.value.activeUser?.id ?: return null
        val waits = autoWeightHolds.any { it.userId == shownId } || shownId in autoReadsWanted
        if (!waits || autoAdjustKnownOrNull(shownId) == null || !rememberedCache.isRead()) return null
        return shownId.takeIf { shownRecordsOf(it) == null }
    }

    /**
     * Under [telemetryLock], as [userId]'s set of [step] (the routine step occurrence shown) is logged, in the section
     * that ends its reps, only if that set is still the current one: their AUTO weight held for it never loads now.
     * The set is done, and a phone's log switches a Work-In rotation to the next lifter only after it, loading their
     * weight only while the dial is as the log left it: a held load landing between would stay on the dial for them.
     * Not when a newer set began while the log saved (the lifter came back to that step, say): its hold is that
     * set's, theirs to lift and log again. A hold dropped here marks the set ([autoSetLiftedUnread]) so that its
     * lift, which the log notes after this, adjusts nothing at any weight, as while the hold was kept
     * ([autoBaseKnownLocked]): one set by hand included. A mark made after the log noted its lift (a log whose engine
     * left the set's reps, or `server-app`'s) stays on that step occurrence, logged already, until the lifter's next
     * log or mark.
     */
    private fun dropHeldLoadOfLoggedSetLocked(userId: String, step: RoutineStep) {
        if (autoWeightHolds.removeAll { it.isFor(userId, step) }) {
            autoSetLiftedUnread[userId] = AutoWeightMark(step, fallbackLb = Double.MAX_VALUE)
        }
    }

    /**
     * Under [telemetryLock], once something a held AUTO step waits for is read (the saved remembered settings, the
     * lifter's Auto-Adjust setting or records) and nothing else it waits for is unknown: loads the weight
     * [autoWeightUnreadLocked] held at the lowest (their AUTO weight, or the step's own with Auto-Adjust OFF), if
     * that step occurrence is still the one shown, for the same lifter, and they haven't set a weight by hand on it
     * since. Holds of steps no longer shown are dropped; one is kept while the kiosk is locked. As a step's own load,
     * never owed by the kiosk itself: refused while the weight reads on or an engage request is unresolved
     * ([loadBlockedNow]), the lifter told. With engagement unknown (no fresh
     * frame reading it on) it goes out flagged `require_disengaged`: a daemon that finds the weight engaged refuses
     * it, and that refusal owes it as any step load's ([handleLoadRefusal]), to go out once fresh telemetry reads the
     * weight off. Not once reps are on the set shown, counted by the board or by hand: it would be logged at a weight
     * not lifted. Whatever comes of it, the set is marked ([autoSetLiftedUnread], unless its weight is the lowest):
     * its lifts at the lowest weight adjust nothing; at the lowest, a mark it had ends. The lifter is told when it
     * doesn't load. [engineLifter]: the lifter the engine has active, taken as shown while the screen lags it.
     */
    private fun loadAutoWeightHeldLocked(engineLifter: String? = null) {
        // One of a set shown as logged for its lifter: dropped and marked as its log drops one
        // ([dropHeldLoadOfLoggedSetLocked]), which leaves it when a newer set began while it saved
        val shownNow = _uiStateFlow.value
        val loggedShown = loggedAwaitingAdvance
        autoWeightHolds.filter {
            it.step === shownNow.routineSteps.getOrNull(shownNow.currentStepIdx) &&
                loggedShown?.isShownFor(shownNow, it.userId) == true
        }.forEach { dropHeldLoadOfLoggedSetLocked(it.userId, it.step) }
        autoWeightHolds.removeAll { !heldStepShownLocked(it, engineLifter) }
        val held = autoWeightHolds.firstOrNull() ?: return
        // Still waiting on another read (the setting, the saved weights, or the lifter's records): kept
        if (autoWeightUnknownLocked(held.userId, held.exerciseId, held.targetReps, program = held.step.programLoadPct != null)) return
        val ui = _uiStateFlow.value
        // The kiosk locked: kept, to load once it is unlocked (the unlock's refresh publishes the records again)
        if (ui.authRequired) return
        autoWeightHolds.remove(held)
        val step = ui.routineSteps.getOrNull(ui.currentStepIdx) ?: return
        val weightLb = routineStepWeightLocked(held.userId, step)
        // Its weight is the lowest: lifted there, the set was lifted at its own weight. Marked also when the lifter
        // set a weight by hand on it (kept, below): a tap that left it at the lowest (a -5 there) must not let a set
        // lifted at the lowest replace the saved weight, and one lifted at a weight they chose above it adjusts as any.
        if (weightLb > ui.weightLimits.minLb) {
            autoSetLiftedUnread[held.userId] = held.mark(ui.weightLimits.minLb)
        } else if (autoSetLiftedUnread[held.userId]?.step === held.step) {
            autoSetLiftedUnread.remove(held.userId)
        }
        if (lifterWeightChangeSeq.get() != held.lifterChangeSeq) return
        // A step change no frame has seen yet: the set shown's count, not the step before's
        syncSetRepKey(ui)
        // Reps on the set (counted or added by hand), the weight on, or an engage not yet resolved: not loaded
        if (setRepTracker.countedReps > 0 || setRepTracker.setReps > 0 || loadBlockedNow()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(AUTO_WEIGHT_READ_NOT_LOADED))
            return
        }
        val snapshot = snapshotOptimisticDialLocked()
        heldAutoLoadSeq.incrementAndGet()
        val tracked =
            setWeightTracked(weightLb, step.mode, step.modifierPct, allowWhileEngaged = false, owedIfLinkLost = false)
        // A refusal of this send owes it as a held AUTO weight, and for its lifter only: a switch ends it
        // ([endLifterWeightIntent]), so its owed copy never goes out for the next lifter
        // ([dropOwedWeightForAnotherLifterLocked], which compares with [activeLifterKey]). For no lifter if the
        // engine names none (the lifter shown is then the UI's fallback), so it isn't dropped as another's while
        // still shown. Noted before any refusal is handled: that takes telemetryLock, held here.
        tracked.seq?.let { seq ->
            synchronized(weightSendLock) {
                heldAutoWeightSeq = seq
                if (tracked.result != MotorSend.REFUSED && weightIntentSeq.get() == seq) {
                    val forLifter = if (activeLifterKey().isEmpty()) "" else held.userId
                    recordLifterWeightLocked(seq, forLifter, pairRevision = null)
                }
            }
        }
        val sent = sentUnlessMotorExpected(tracked.result)
        if (sent == MotorSend.SENT) return
        if (sent == MotorSend.NO_LINK) {
            restoreOptimisticDialLocked(snapshot, tracked)
        }
        if (!_uiStateFlow.value.authRequired) _effectsFlow.tryEmit(KioskEffect.ShowMessage(AUTO_WEIGHT_READ_NOT_LOADED))
    }

    /**
     * Under [telemetryLock]: whether the routine step shown is [held]'s step occurrence, for its lifter: the one who
     * lifts it now ([lifterLiftingLocked]), or [lifterShown] in its place. The step is the screen's own: the routine
     * steps and the step index live only there, changed under this lock.
     */
    private fun heldStepShownLocked(held: AutoWeightHeld, lifterShown: String? = null): Boolean {
        val ui = _uiStateFlow.value
        val step = ui.routineSteps.getOrNull(ui.currentStepIdx) ?: return false
        val lifter = lifterShown ?: lifterLiftingLocked(ui) ?: return false
        return held.isFor(lifter, step) && ui.activeExerciseId == step.exerciseId
    }

    /**
     * Under [telemetryLock]: the lifter who lifts the step shown now. The engine's ([activeLifterKey]): a Work-In
     * rotation, made as a set is logged, makes the partner its lifter at once, while the screen's copy follows through
     * the session mirror and can still show the lifter who logged, whose AUTO weight must not go out for the partner.
     * The screen's while it shows a server's lifter over the engine's ([serverLifterOverlay]), or the engine has none.
     * That overlay matched by lifters, not by instances: by the lifter the state shown names (a queued workout, or any
     * other change of the screen's copy alone, replaces that instance), and only while the engine's lifter hasn't
     * changed since it was taken ([serverLifterOverlayRevision]; a session or rest timer started replaces the engine's
     * instance with the same lifter), so an overlay left from a server state before a rotation, a switch or Work-In
     * turned on offline never comes back when the engine's lifter returns to the one it was over.
     */
    private fun lifterLiftingLocked(ui: KioskUiState): String? {
        val (engine, engineLifterRevision) = localEngine.sessionStateWithLifterRevision()
        val overlaid = serverLifterOverlay?.let { (overlay, _) ->
            overlay.activeUserId == ui.sessionState.activeUserId && serverLifterOverlayRevision == engineLifterRevision
        } == true
        return engine.activeUserId.takeIf { !overlaid && it.isNotBlank() } ?: ui.activeUser?.id
    }

    /** Tests only: whether a read of the saved remembered settings has landed ([RememberedSettingsCache.isRead]). */
    internal fun rememberedReadForTest(): Boolean = synchronized(telemetryLock) { rememberedCache.isRead() }

    /** Tests only: how long [loadRememberedSettings] waits for queued saves, for [REMEMBERED_RELOAD_WAIT_MS]. */
    @Volatile
    internal var rememberedReloadWaitMsForTest: Long? = null

    /**
     * Tests only: the first wait of [retryRememberedReadLocked]'s runs, in place of
     * [RememberedSettingsCache.READ_RETRY_MS] (each later wait doubles it).
     */
    @Volatile
    internal var rememberedReadRetryMsForTest: Long? = null

    /** Tests only: runs in [loadRememberedSettings] as it waits for queued saves (inside that wait's time limit). */
    @Volatile
    internal var whileRememberedSavesAwaitedForTest: (suspend () -> Unit)? = null

    /** Tests only: runs in [loadRememberedSettings] just before its database read (a throw fails the read). */
    @Volatile
    internal var beforeRememberedReadForTest: (suspend () -> Unit)? = null

    /** A Work-In partner's remembered Free Lift weight on an exercise (engine.logSet's partner target), or null. */
    private fun rememberedFreeLiftWeightLb(userId: String, exerciseId: String): Double? =
        synchronized(telemetryLock) { rememberedCache.freeLift(userId, exerciseId)?.weightLb }

    /**
     * For a phone's set log ([logRemoteSet]'s save, engine.logSet's `rememberedPartnerWeightLb`): the Work-In
     * partner's remembered Free Lift weight, as the kiosk's own Free Lift log gives it, but only while the kiosk
     * shows Free Lift on [sessionId]'s [exerciseId] as the engine works out the rotation. Null otherwise (a
     * routine step, another set): the PR-based target then applies as before. Never suspends under the lock.
     */
    fun remoteFreeLiftPartnerWeightLb(sessionId: String, exerciseId: String): suspend (String, String) -> Double? =
        { partnerId, partnerExerciseId ->
            synchronized(telemetryLock) {
                val ui = _uiStateFlow.value
                val freeLiftShown = ui.routineSteps.isEmpty() && ui.sessionState.activeSessionId == sessionId &&
                    ui.activeExerciseId == exerciseId && partnerExerciseId == exerciseId
                if (freeLiftShown) rememberedCache.freeLift(partnerId, partnerExerciseId)?.weightLb else null
            }
        }

    /**
     * For a phone's set log in a routine the Companion runs (its body's `nextStep`): the step it is followed by,
     * for a Work-In partner's weight ([LocalWorkoutEngine.logSet]'s `partnerNextStep`). Its prescribed weight for
     * the partner is the one the kiosk's own Next loads for them ([routineStepWeightFor]): a fixed step's typed
     * weight, an AUTO one (an [autoRepGoal]) their own AUTO weight at that rep goal.
     */
    fun companionPartnerNextStep(
        exerciseId: String,
        mode: String,
        modifierPct: Int,
        targetWeightLb: Double,
        autoRepGoal: Int?,
        programLoadPct: Double? = null
    ): PartnerNextStep {
        // Only the fields routineStepWeightFor reads matter (a fixed step's weight reads no rep goal); the rest
        // place no step.
        val step = RoutineStep(
            blockIndex = 0, blockType = "STRAIGHT_SET", itemIndex = 0, exerciseId = exerciseId, setNumber = 1,
            totalSetsInItem = 1, targetReps = autoRepGoal ?: 1, targetWeightLb = targetWeightLb, mode = mode,
            modifierPct = modifierPct, restSeconds = 0, autoWeight = autoRepGoal != null, programLoadPct = programLoadPct
        )
        return PartnerNextStep(exerciseId, mode, modifierPct, program = programLoadPct != null && autoRepGoal != null) { partnerId -> routineStepWeightFor(partnerId, step) }
    }

    /**
     * For a phone's set log in a routine the Companion runs (its body's `autoStep`): the AUTO step the set was
     * lifted on, its [targetReps] rep goal and its own [mode] and [modifierPct], for [logRemoteSet] to remember the
     * lift at, as the kiosk's own AUTO sets are. Only the fields [withAutoFieldsLocked] and [noteFirstSetLoggedLocked]
     * read matter.
     */
    fun companionAutoStep(exerciseId: String, targetReps: Int, mode: String, modifierPct: Int): RoutineStep =
        RoutineStep(
            blockIndex = 0, blockType = "STRAIGHT_SET", itemIndex = 0, exerciseId = exerciseId, setNumber = 1,
            totalSetsInItem = 1, targetReps = targetReps, targetWeightLb = 0.0, mode = mode,
            modifierPct = modifierPct, restSeconds = 0, autoWeight = true
        )

    /**
     * Under [telemetryLock], for a phone's set log while the kiosk shows no routine (the Companion runs it):
     * [noted], the lift [rememberLoggedLocked] remembered for the set shown, remembered again at [autoStep]'s
     * rep goal with its Auto-Adjust fields, so the AUTO weight it loads next follows the lift, as after the
     * kiosk's own AUTO sets. Nothing for another exercise's step, a lift already remembered for a routine step,
     * or a lifter with Auto-Adjust OFF (their AUTO steps load the step's own weight). Returns the AUTO lift, else
     * [noted].
     */
    private fun rememberCompanionAutoLocked(noted: RememberedLift, autoStep: RoutineStep?, pausedReps: Int, ui: KioskUiState): RememberedLift {
        if (autoStep == null || !autoStep.autoWeight || ui.routineSteps.isNotEmpty()) return noted
        if (noted.routineTargetReps != null || autoStep.exerciseId != noted.exerciseId) return noted
        val auto = withAutoFieldsLocked(noted.copy(routineTargetReps = autoStep.targetReps, pausedReps = pausedReps), autoStep, ui)
        return if (auto.autoStep) rememberLocked(withSideOneLocked(auto, autoStep)) else noted
    }

    /**
     * Under [telemetryLock]: what a Free Lift pick of [exercise] loads for [userId]: their remembered
     * Free Lift weight, mode and modifier on it, else [fallbackWeightLb] (the PR-based suggestion; null
     * leaves the weight), with a load-adding weight mode reset to standard at 0% on an exercise they
     * never did, keeping Spotter or Burnout ([ExerciseSettingsPolicy.forFreeLift]). The attachment is
     * not part of it: it resolves through [KioskUiState.accessoryFor].
     */
    private fun freeLiftSettingsLocked(userId: String?, exercise: Exercise, fallbackWeightLb: Double?): ExerciseSettings {
        val pref = userId?.let { rememberedCache.freeLift(it, exercise.id) }
        return ExerciseSettingsPolicy.forFreeLift(exercise, pref, fallbackWeightLb, _telemetryFlow.value.profileMode)
    }

    /**
     * Sends [settings]' load, as a step or exercise change sends its own (flagged, never under load). A
     * mode reset with no weight to load goes out with the weight shown; nothing to load is sent.
     */
    private fun sendFreeLiftLoad(settings: ExerciseSettings): WeightSendResult = when {
        settings.weightLb != null ->
            setWeightTracked(settings.weightLb, settings.mode, settings.modifierPct, allowWhileEngaged = false, owedIfLinkLost = false)
        settings.mode != null ->
            setWeightTracked(_telemetryFlow.value.targetWeightLb, settings.mode, settings.modifierPct, allowWhileEngaged = false, owedIfLinkLost = false)
        else -> WeightSendResult(MotorSend.SENT, null)
    }

    /**
     * After a lifter switch ([seq] committed) in Free Lift: the incoming lifter's remembered Free Lift
     * settings on the exercise shown, instead of the PR-based suggestion. Under [telemetryLock], only
     * while [seq] is still the latest switch, [userId] is still the lifter shown and no routine is on
     * screen (a routine step keeps the suggestion it always had). Returns whether they had any.
     * Nothing loads if the lifter set a weight by hand since they were published
     * ([lifterChangeAtPublish] is no longer [lifterWeightChangeSeq]: a tap while the switch's refresh
     * ran), and it stays (it still counts as having some: no suggestion replaces it either).
     */
    private fun loadRememberedFreeLiftAfterSwitch(seq: Long, userId: String, lifterChangeAtPublish: Long): Boolean = synchronized(telemetryLock) {
        val ui = _uiStateFlow.value
        if (switchUserSeq.get() != seq || ui.activeUser?.id != userId || ui.routineSteps.isNotEmpty()) return@synchronized false
        val exercise = ui.activeExercise ?: return@synchronized false
        val settings = freeLiftSettingsLocked(userId, exercise, null).takeIf { it.remembered } ?: return@synchronized false
        if (lifterWeightChangeSeq.get() != lifterChangeAtPublish) return@synchronized true
        // For this lifter only, as the PR-based suggestion: owed while the board link is down, it
        // doesn't go out once another lifter is picked ([sendLifterWeight]).
        settings.weightLb?.let { w ->
            sendLifterWeight(userId) { setWeightTracked(w, settings.mode, settings.modifierPct, allowWhileEngaged = false) }
        }
        true
    }

    /**
     * Server sync: the server rotated Work-In to [userId] ([WsInboundMessage.PartnerRotated], after its
     * refresh). In Free Lift, their remembered Free Lift weight on the exercise loads (weight only, as
     * a kiosk log's rotation does), as a change request: only while the weight may not be on, the
     * rotated lifter is still the one shown on [exerciseId], and no change was asked for since the
     * message arrived ([changeSeqAtRotation]). Flagged like every automatic load.
     */
    private fun loadRotatedPartnerFreeLiftWeight(userId: String, exerciseId: String, changeSeqAtRotation: Long) {
        val stillCurrent = { now: KioskUiState ->
            now.routineSteps.isEmpty() && now.activeUser?.id == userId &&
                (exerciseId.isBlank() || now.activeExercise?.id == exerciseId)
        }
        // Looked up before the claim: nothing remembered claims no change request.
        val weightLb = synchronized(telemetryLock) {
            val now = _uiStateFlow.value
            if (!stillCurrent(now) || loadBlockedNow()) null
            else now.activeExercise?.let { rememberedCache.freeLift(userId, it.id)?.weightLb }
        } ?: return
        if (!exerciseChangeSeq.compareAndSet(changeSeqAtRotation, changeSeqAtRotation + 1)) return
        applyExerciseChange(
            changeSeqAtRotation + 1,
            stillCurrent,
            send = {
                sendAttachmentAndWeight(null, loadFor = _uiStateFlow.value.activeExercise?.id) {
                    // For the rotated lifter only: a refusal's owed copy never goes out for another lifter
                    sendLifterWeight(userId) {
                        setWeightTracked(weightLb, null, null, allowWhileEngaged = false, owedIfLinkLost = false)
                    }
                } == MotorSend.SENT
            },
            change = { it }
        )
    }

    /**
     * Under [telemetryLock], for each frame: a live frame was published ([motorFrameSeen]), and one
     * reading the weight off (on the link that sent it, too) means a lift engaged from here on is the
     * lifter taking over ([launchRestoreSawWeightOff]).
     */
    private fun noteFrameForLaunchRestoreLocked(frame: TelemetryFrame, live: Boolean) {
        if (!live || frame.linkLost) return
        motorFrameSeen = true
        if (!frame.weightEnabled && !isWeightCurrentlyEngaged()) launchRestoreSawWeightOff = true
    }

    /**
     * Runs the launch restore ([maybeRestoreSettingsOnLaunch]) while it is still pending: once the
     * kiosk is ready, on every weight-off frame, a daemon connect and a server socket open. At most one
     * at a time.
     */
    private fun scheduleLaunchRestoreIfPending() {
        if (!launchRestoreReady || launchSettingsRestored.get()) return
        if (!launchRestoreInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                maybeRestoreSettingsOnLaunch()
            } finally {
                launchRestoreInFlight.set(false)
            }
        }
    }

    /**
     * Whether the launch restore may go out on what telemetry shows: while a motor is expected
     * ([motorLinkExpected]), only with a fresh frame confirming the weight off ([weightOffConfirmed]),
     * never on a frame that went stale (a stalled stream, a link reconnecting), as the other loads the
     * kiosk makes by itself ([automaticLoadAllowed]). With no motor expected nothing can confirm it,
     * and the restore goes ahead as every change does then.
     */
    private fun weightOffFreshForLaunchRestore(): Boolean =
        !motorLinkExpected() || weightOffConfirmed(monotonicNowMs())

    /** Unit tests only: no launch restore attempt is running. */
    internal fun launchRestoreIdleForTest(): Boolean = !launchRestoreInFlight.get()

    /**
     * Unit tests only: the launch restore is over (it went out or was given up for good), with no attempt running. Final
     * once true: nothing schedules an attempt after [launchSettingsRestored] is set and no attempt is running. Read again
     * after the in-flight flag, so an attempt that gave its claim back between the two reads isn't taken for settled.
     * Its commands are queued on their sockets by then, not necessarily received.
     */
    internal fun launchRestoreSettledForTest(): Boolean =
        launchSettingsRestored.get() && !launchRestoreInFlight.get() && launchSettingsRestored.get()

    /** Unit tests only: runs after a server Work-In rotation's refresh, before the partner's remembered weight loads. */
    @Volatile
    internal var beforeRotatedPartnerLoadForTest: (() -> Unit)? = null

    /** Unit tests only: runs as the launch restore reads the lifter's latest remembered exercise (it may throw). */
    @Volatile
    internal var beforeLatestExercisePrefReadForTest: (() -> Unit)? = null

    /** Unit tests only: runs as the launch restore has claimed its change request, before it checks and sends. */
    @Volatile
    internal var afterLaunchRestoreClaimForTest: (() -> Unit)? = null

    /** Unit tests only: runs as a remembered-settings row is about to be saved (it may throw, failing the save). */
    @Volatile
    internal var beforeRememberedSaveForTest: ((ExercisePref) -> Unit)? = null

    /** Unit tests only: waits until every remembered-settings save queued so far has run. */
    internal suspend fun awaitRememberedSavesForTest() = rememberSaves.awaitAll()

    /** Unit tests only: the kiosk is ready for the launch restore (bootstrap and unlock done). */
    internal fun markLaunchRestoreReadyForTest() {
        launchRestoreReady = true
        scheduleLaunchRestoreIfPending()
    }

    /**
     * On app launch, once a live frame shows the weight off (and, while a motor is expected, a fresh
     * one still does where it is sent: [weightOffFreshForLaunchRestore]): reopen Free Lift on the exercise the
     * active lifter last did in Free Lift, with their remembered weight, mode and modifier on it and its
     * attachment ([KioskUiState.accessoryFor]), as one change request ([applyExerciseChange]). Stays
     * pending (retried on later weight-off frames) while not ready, before a live frame, while the
     * weight may be on, while the boot motor handoff runs, with a motor expected but no link to it, or
     * while the daemon reports its board link lost. An attempt that couldn't go out (no link carried it,
     * or the motor refused it) gives its claim back and the next waits [launchRestoreRetryMs].
     * Given up for good once the lifter took over: anything that changed the screen since launch
     * ([exerciseChangeSeq] moved, a server exercise held), a routine on screen, a lifter switch, a
     * Work-In rotation, or an engage after the weight was seen off. A Free Lift log loads nothing, so
     * it doesn't count: the restore then reopens that set's exercise and settings.
     */
    private suspend fun maybeRestoreSettingsOnLaunch() {
        // Read before anything else: a change made after this makes the claim below fail
        val observed = exerciseChangeSeq.get()
        if (!launchRestoreReady || launchSettingsRestored.get()) return
        if (observed != launchRestoreBaseSeq.get() || launchRestoreTakenOver.get()) {
            launchSettingsRestored.set(true)
            return
        }
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        if (ui.routineSteps.isNotEmpty() || synchronized(telemetryLock) { heldServerExercise != null }) {
            // Never restore into Free Lift later (e.g. once the routine finishes)
            launchSettingsRestored.set(true)
            return
        }
        // Only after a live frame was published (before it the default frame reads "off") and the
        // weight can't be on; never while the boot hook is still handing the motor to the daemon.
        if (!motorFrameSeen || loadBlockedNow() || !weightOffFreshForLaunchRestore()) return
        // No send can reach the motor while the daemon reports its board link down, and after an
        // attempt that gave its claim back the next one waits out the backoff: both stay pending.
        if (motorBoardLinkLost() || monotonicNowMs() < launchRestoreRetryAtMs) return
        if (!com.swonal.kiosk.receiver.BootMotorGate.shared.launchMotorSettingsAllowed()) return
        if (motorLinkExpected() && !localDaemon.connected.value && !canSendMotorViaServer()) return
        val uid = ui.activeUser?.id ?: return
        val versionBefore = synchronized(telemetryLock) { rememberedCache.version() }
        // A lift released or logged just before (one in progress when the app started) is saved first,
        // so it counts as the latest exercise
        rememberSaves.awaitAll()
        val read = runCatchingCancellable {
            beforeLatestExercisePrefReadForTest?.invoke()
            localEngine.getLatestExercisePref(uid)
        }
        if (read.isFailure) {
            // Not "nothing remembered": the restore stays pending, and a weight-off frame retries it once
            // the backoff has passed, so a read that keeps failing isn't retried on every frame
            launchRestoreRetryAtMs = monotonicNowMs() + launchRestoreRetryMs
            runCatching { android.util.Log.w("SwonalRepo", "Reading the latest remembered exercise failed", read.exceptionOrNull()) }
            return
        }
        val latest = read.getOrNull()
        val nothingRemembered = latest == null &&
            synchronized(telemetryLock) { rememberedCache.freeLiftNotedSince(uid, versionBefore) } == null
        if (nothingRemembered) {
            launchSettingsRestored.set(true)
            return
        }
        val request = LaunchRestoreClaim.claim(observed, exerciseChangeSeq, launchSettingsRestored) ?: return
        afterLaunchRestoreClaimForTest?.invoke()
        var restoredId: String? = null
        // Nothing to restore after all (the exercise is gone, or nothing is remembered on it): final
        var nothingToSend = false
        var sent: MotorSend? = null
        val applied = applyExerciseChange(
            request,
            stillCurrent = { now ->
                // A takeover since the claim (a weight, mode or attachment set by hand) ends it too
                !launchRestoreTakenOver.get() &&
                    now.routineSteps.isEmpty() && now.activeUser?.id == uid && heldServerExercise == null &&
                    now.activeExerciseId == ui.activeExerciseId
            },
            send = send@{
                // The weight-off frame that let it start may be old by now (the read can take a while,
                // and a stalled or reconnecting link sends nothing newer): never sent on stale "off".
                // Nothing is sent, so the claim is given back and a fresh weight-off frame retries.
                if (!weightOffFreshForLaunchRestore()) return@send false
                val now = _uiStateFlow.value
                // Chosen only now, under the claim and with the weight off: a lift noted since the read
                // (e.g. a Free Lift log that landed meanwhile) is newer than the database's latest
                val exerciseId = rememberedCache.freeLiftNotedSince(uid, versionBefore) ?: latest?.exerciseId
                val exercise = now.exercises.firstOrNull { it.id == exerciseId }
                val pref = exercise?.let { rememberedCache.freeLift(uid, it.id) ?: latest?.takeIf { l -> l.exerciseId == it.id } }
                val settings = exercise?.let { ExerciseSettingsPolicy.forFreeLift(it, pref, null, _telemetryFlow.value.profileMode) }
                    ?.takeIf { it.remembered }
                if (exercise == null || settings == null) {
                    nothingToSend = true
                    return@send false
                }
                restoredId = exercise.id
                sendAttachmentAndWeight(now.accessoryFor(exercise, null, uid), loadFor = exercise.id) { sendFreeLiftLoad(settings) }
                    .also { sent = it } == MotorSend.SENT
            },
            change = {
                it.copy(activeTemplateName = null, routineSteps = emptyList(), currentStepIdx = 0, activeExerciseId = restoredId)
            }
        )
        if (!applied) {
            // Not applied because it couldn't be, yet (the weight came on or an engage is unresolved,
            // no link carried it, or the daemon refused it): release the claim so a later weight-off
            // frame or reconnect tries again, unless the lifter took over or asked for a change since.
            // A send that went out but no longer applied (the screen moved on) is the lifter's. A released
            // claim leaves its request unapplied, so a server Work-In rotation keeps its own weight until
            // the next change applies (see PartnerRotated). So does one a hand change took over after the
            // claim: it ends here with nothing sent.
            if (LaunchRestoreClaim.retryable(nothingToSend, sent) &&
                LaunchRestoreClaim.release(request, exerciseChangeSeq, launchRestoreBaseSeq, launchSettingsRestored, launchRestoreTakenOver)
            ) {
                launchRestoreRetryAtMs = monotonicNowMs() + launchRestoreRetryMs
            }
            return
        }
        val exerciseId = restoredId ?: return
        if (exerciseId != ui.activeExerciseId) resetReps()
        refreshOverload(uid, exerciseId)
    }

    // --- User, Partner, Theme, Unit, Preferences ---

    fun switchUser(userId: String) {
        switchUser(userId, workInWeight = null)
    }

    /**
     * @param workInWeight set for a Work-In rotation ([logRemoteSet]): instead of the PR-based
     *   suggestion, the partner's weight, if it still applies once the switch is made (null: none),
     *   read under [telemetryLock] ([applyWorkInWeight]).
     * @param onlyIf read under [telemetryLock] as the switch registers, and again in the same
     *   [telemetryLock] section that publishes the new lifter (a step change can apply while their
     *   attachment loads), each time given the switch sequence as it was before this switch
     *   registered: false, and it isn't made. A step change applies either before that section,
     *   and the switch isn't made, or after it, and sees the new lifter published.
     * @return whether the switch was registered (it can still be overtaken by a newer one).
     */
    private fun switchUser(
        userId: String,
        onlyIf: ((switchSeqBefore: Long) -> Boolean)? = null,
        workInWeight: (() -> WeightCommand?)?
    ): Boolean {
        if (_uiStateFlow.value.authRequired) return false
        // Quick switches A -> B -> C compare C's attachment with A's, the first of the chain: a
        // switch overtaken by a newer one applies nothing. Registering (sequence, chain start, gate
        // generation) and committing below share telemetryLock, so an older switch either
        // commits before this one reads the generation or sees it was overtaken and does nothing;
        // it can never invalidate this one's generation. A tap after this point still wins over this
        // switch's result (automatic changes don't count: the commit resolves from current state).
        val (seq, gateGeneration) = synchronized(telemetryLock) {
            if (onlyIf?.invoke(switchUserSeq.get()) == false) return false
            // A lifter switch is the lifter taking over: the launch restore never moves the screen after it.
            markLaunchRestoreTakenOver()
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
            // However the latest switch's chain ends (a step below throwing or cancelled included),
            // it settles ([settledSwitchSeq]), or a phone's Work-In log would hold the partner's turn
            // for good.
            // The lifter's latest hand weight change as they are published: one after it (a tap while
            // the refresh below waits on the network) is theirs, and no automatic load replaces it.
            var lifterChangeAtPublish = -1L
            var heldAutoLoadAtPublish = -1L
            val current = try { switchUserMutex.withLock {
                if (switchUserSeq.get() != seq) return@withLock false
                // The new lifter's default can change the current exercise's attachment. Loaded
                // before they are shown, so the commit below follows without waiting on anything
                // (their save for the next launch comes after the commit): the step never shows
                // their attachment while the motor and the daemon's declaration still have the
                // previous lifter's. Also before the slower user-scoped refresh (music can take seconds).
                loadPreferredAccessories(listOf(userId))
                afterSwitchAccessoriesLoadedForTest?.invoke()
                if (switchUserSeq.get() != seq) return@withLock false
                // Looked up first, so nothing between the check and the publish below suspends. A
                // failed lookup switches no one (the chain ends unsettled here, and settles below).
                val user = runCatching { localEngine.findUser(userId) }.getOrElse {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(LIFTER_NOT_SWITCHED))
                    return@withLock false
                }
                synchronized(telemetryLock) {
                    if (switchUserSeq.get() != seq) return@withLock false
                    // Still wanted once the attachment is loaded: a step change doesn't overtake a
                    // switch, so a guarded one (a Work-In rotation) checks again here, in the same
                    // section as the publish. If not, it ends the chain like the commit below, with
                    // nothing to apply: no lifter was published.
                    // The engine's lifter before this switch: the UI's can already show the new one (the
                    // engine's state is mirrored there as soon as it changes).
                    var engineLifterBefore = ""
                    val nextState = localEngine.withSessionStateLocked { state ->
                        engineLifterBefore = state.activeUserId
                        if (onlyIf != null && !onlyIf(seq - 1)) null
                        else user?.let { localEngine.activateUser(it) } ?: state
                    }
                    if (nextState == null) {
                        switchStartAccessory = null
                        switchStartStep = null
                        settledSwitchSeq = seq
                        return@withLock false
                    }
                    settledSwitchSeq = seq
                    // A Work-In partner's weight or a coach load scoped to its lifter, still on its way (or owed), is theirs alone: ended
                    // before the new lifter reaches the UI, so no frame or engage puts it on them
                    // meanwhile. (weightSendLock may be taken under telemetryLock.) Only for a lifter
                    // who is actually published: an unknown id leaves the current lifter, and their
                    // weight, in place.
                    if (user != null) endLifterWeightIntent(userId)
                    // An open "No reps counted" prompt asks about the previous lifter's set: it closes
                    // as the next lifter is shown (its count is no longer logged). Not for an unknown
                    // id, which leaves the current lifter, and their set, in place.
                    if (user != null && userId != _uiStateFlow.value.activeUser?.id) dismissRepPromptLocked()
                    // The coach's answer is the previous lifter's: gone as the new lifter is shown, never
                    // theirs to tap. (coachReplyLock is never held while taking telemetryLock.)
                    val lifterBefore = engineLifterBefore.takeIf { it.isNotBlank() } ?: _uiStateFlow.value.activeUser?.id
                    afterSwitchActivatedForTest?.invoke()
                    if (user != null && userId != lifterBefore) dropCoachAnswer(userId)
                    // The previous lifter's +5 hint isn't the next one's: the pill waits for their own, in the same update.
                    val lifterChanged = user != null && userId != lifterBefore
                    _uiStateFlow.update {
                        it.copy(sessionState = nextState, overloadSuggestion = if (lifterChanged) null else it.overloadSuggestion)
                    }
                    // Also again for the lifter shown while their weight still loads (a second tap on their name):
                    // this switch then does the load the overtaken one won't.
                    if (user != null && (lifterChanged || switchLoadWaitOnLocked())) {
                        // A +/- tap worked out before this stepped from the previous lifter's load ([stepWeight]).
                        if (lifterChanged) weightLoadSeq.incrementAndGet()
                        // Until a load moves the dial (or they have none), it still shows the previous lifter's: the
                        // weight buttons wait ([switchLoadWait]), until this switch's coroutine ends at the latest.
                        switchLoadWait = SwitchLoadWait(user.name, monotonicNowMs() + switchLoadWaitMs, dialLoadSeq.get())
                    }
                    // A Companion's step load for the previous lifter ends with the switch, not on the next frame:
                    // with none between, a switch back would otherwise find it theirs again and send it.
                    // Avoid publishing held=false when the incoming Work-In rotation installs its hold right after.
                    val installSwitchHold = workInWeight != null && user != null
                    remoteStepLoad?.takeIf { it.userId != nextState.activeUserId.takeIf { id -> id.isNotBlank() }.orEmpty() }
                        ?.let { settleRemoteStepLoad(_telemetryFlow.value, live = false, publishHold = !installSwitchHold) }
                    // A Work-In rotation's weight is decided only after the commit and save below: held from here, so a
                    // press can't start the partner's set at the previous lifter's load meanwhile.
                    if (installSwitchHold) holdButtonUntilSwitchWeightLocked(seq)
                    lifterChangeAtPublish = lifterWeightChangeSeq.get()
                    heldAutoLoadAtPublish = heldAutoLoadSeq.get()
                }
                afterSwitchPublishedForTest?.invoke()
                // The held count belongs to the previous user: drop it now, not on the next telemetry frame.
                syncSetRepKey()
                if (user != null) {
                    clearLiveHeartRateIfOwnerMismatch(userId)
                }
                if (canSendMotorViaServer()) {
                    sendWs(
                        buildJsonObject {
                            put("type", "set_active_user")
                            put("userId", userId)
                        }
                    )
                }
                // Under telemetryLock, like every step change's send and show: the attachment is
                // resolved for the step shown, and declared to the daemon as its attachment.
                synchronized(telemetryLock) {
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
                        if (_uiStateFlow.value.activeUser?.id == userId && change != null &&
                            motorAccessoryGate.applyIfUnchangedSince(change, gateGeneration)
                        ) {
                            noteGateAttachment(change)
                        }
                    }
                }
                // Saved for the next launch only once the attachment is committed: the save can wait
                // on the DB, and the motor and the daemon's declaration must not keep the previous
                // lifter's attachment meanwhile. Saved even if a newer switch overtook the commit:
                // this lifter was published. A failed save must not stop the rest of the handover
                // (server notify, refresh) or crash the kiosk.
                if (user != null) saveAfterPublish("Active lifter not saved") { localEngine.persistCurrentActiveUser() }
                true
            } } finally {
                // Still the latest and never settled: it ends its chain with nothing to publish.
                synchronized(telemetryLock) {
                    if (switchUserSeq.get() == seq && settledSwitchSeq < seq) {
                        switchStartAccessory = null
                        switchStartStep = null
                        settledSwitchSeq = seq
                    }
                }
            }
            afterSwitchCommitSettledForTest?.invoke(userId)
            // Overtaken while it ran: the newer switch does the refresh and the weight suggestion.
            if (!current || switchUserSeq.get() != seq) return@launch
            if (workInWeight != null) {
                applyWorkInWeight(seq, userId, workInWeight)
                // The partner's weight went out (or was owed, or the motor had it): the buttons go from it now.
                endSwitchLoadWait(seq)
                // Decided: its own hold, if it sent or owes one, is in place; nothing more to wait for otherwise.
                releaseSwitchWeightHold(seq)
                refreshUserScopedData(userId)
                return@launch
            }
            refreshUserScopedData(userId)
            if (!isWeightCurrentlyEngaged()) {
                if (loadRememberedFreeLiftAfterSwitch(seq, userId, lifterChangeAtPublish)) return@launch
                val exId = _uiStateFlow.value.activeExercise?.id
                val pr = _uiStateFlow.value.prs.firstOrNull { it.exerciseId == exId }
                if (pr != null && pr.maxWeightLb > 0) {
                    val suggested = (round((pr.maxWeightLb * 0.85) / 5.0) * 5.0)
                        .coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
                    // For this lifter only: owed while the board link is down, it doesn't go out
                    // once another lifter is picked ([sendLifterWeight]).
                    // Not over a weight they set by hand since they were shown ([lifterWeightChangeSeq]), nor over a
                    // held AUTO step's weight that loaded since ([heldAutoLoadSeq]: their records, read by this
                    // switch's refresh, let it load), nor while their AUTO step is still held at the lowest weight
                    // ([autoWeightHolds]: no guessed weight before what it waits for is read).
                    val stillValid = {
                        lifterWeightChangeSeq.get() == lifterChangeAtPublish &&
                            heldAutoLoadSeq.get() == heldAutoLoadAtPublish &&
                            autoWeightHolds.none { it.userId == userId }
                    }
                    sendLifterWeight(userId, stillValid = stillValid) {
                        setWeightTracked(suggested, null, null, allowWhileEngaged = false)
                    }
                }
            }
        }.invokeOnCompletion {
            // However the latest switch ended (its load sent, none found, failed): the weight buttons wait no longer
            // ([switchLoadWait]); an overtaken one leaves the wait to the newer. Runs as the switch's job completes (on
            // its thread, or on this caller's if it already has; switchUser is never called holding weightSendLock):
            // it takes telemetryLock, briefly, and nothing else.
            endSwitchLoadWait(seq)
            // However it ended (overtaken, or failed before its weight was decided), its own hold goes. Run as the
            // coroutine ends, outside every lock, or here if it already has (nothing cancels [scope] from under a lock,
            // and no caller holds weightSendLock).
            releaseSwitchWeightHold(seq)
        }
        return true
    }

    /** Runs in [switchUser] once the new lifter's default attachment is loaded, before they are published. */
    internal var afterSwitchAccessoriesLoadedForTest: (suspend () -> Unit)? = null

    /** Unit tests only: runs in [executeCoachAction] after a coach load reads the dial, before its [telemetryLock] block. */
    @Volatile
    internal var beforeCoachLoadLockForTest: (() -> Unit)? = null

    /** Unit tests only: runs in [executeCoachAction] once a coach load's [telemetryLock] block has returned (sent or not). */
    @Volatile
    internal var afterCoachLoadSendForTest: (() -> Unit)? = null

    /** Unit tests only: runs in [switchUser] once the engine has the new lifter, before the coach's answer is dropped. */
    @Volatile
    internal var afterSwitchActivatedForTest: (() -> Unit)? = null

    /**
     * Runs in [switchUser]'s coroutine once its commit is done or skipped (overtaken), with the
     * lifter it was for. Outside every lock.
     */
    internal var afterSwitchCommitSettledForTest: ((userId: String) -> Unit)? = null

    /**
     * Runs in [switchUser] just after the new lifter is published, before the rest of the commit
     * (the attachment commit, then the lifter's save for the next launch).
     */
    internal var afterSwitchPublishedForTest: (() -> Unit)? = null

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

    fun setPartnerMode(enabled: Boolean, partnerId: String? = null, expectedActiveUserId: String? = null) {
        synchronized(telemetryLock) {
            val ui = _uiStateFlow.value
            if (ui.authRequired || (enabled && ui.sessionState.partnerModeEnabled)) return
            val server = prefs.syncServerUrl
            val usesControlSocket = usesServerControlSocket()
            if (!usesControlSocket && prefs.hasPendingWorkInStop(server)) {
                prefs.setPendingWorkInStop(server, false)
            }
            if (enabled && usesControlSocket && prefs.hasPendingWorkInStop(server)) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage("Waiting for the server to confirm Work In stopped."))
                return
            }
            val engine = localEngine.getSessionState()
            val ids = if (enabled) {
                if (isWeightCurrentlyEngaged()) return
                val active = ui.activeUser ?: return
                if (active.id != engine.activeUserId &&
                    serverLifterOverlay?.let { (shown, underlying) -> shown === ui.sessionState && underlying === engine } != true
                ) return
                if (expectedActiveUserId != null && active.id != expectedActiveUserId) return
                val others = ui.users.filter { it.id != active.id }
                val partner = if (partnerId == null) others.singleOrNull() else others.find { it.id == partnerId }
                listOf(active.id, partner?.id ?: return)
            } else null
            // A legacy enable can already be in the engine while the screen still shows Work In off.
            if (!enabled) {
                val off = localEngine.setPartnerMode(false)
                _uiStateFlow.update { it.copy(sessionState = it.sessionState.copy(partnerModeEnabled = off.partnerModeEnabled)) }
                if (usesControlSocket) {
                    prefs.setPendingWorkInStop(server, true)
                    retryPendingWorkInStop()
                    return
                }
            }
            if (ui.wsConnected) {
                val sent = sendWs(
                    buildJsonObject {
                        put("type", "set_partner_mode")
                        put("enabled", enabled)
                        if (ids != null) {
                            put("expectedActiveUserId", ids.first())
                            putJsonArray("partnerUserIds") { ids.forEach { add(JsonPrimitive(it)) } }
                        }
                    }
                )
                if (!sent) _effectsFlow.tryEmit(KioskEffect.ShowMessage("Work In could not reach the server. Try again."))
                return
            }
            if (!enabled) return
            val nextState = localEngine.setPartnerMode(true, ids, displayedLifterId = ids?.first(), expectedState = engine)
            _uiStateFlow.update { it.copy(sessionState = nextState) }
            if (engine.activeUserId != nextState.activeUserId) scope.launch { localEngine.persistCurrentActiveUser() }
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

    /**
     * Saves the active profile's first day of the week (a java.util.Calendar day constant).
     * [onDone] runs once the save has finished or was refused, on the repository's scope.
     */
    fun setWeekStart(forUserId: String?, day: Int, onDone: () -> Unit = {}) {
        // Saves only to the profile the row was drawn for, and only while it is still the active one.
        fun stillActive() = !_uiStateFlow.value.authRequired && forUserId != null &&
            _uiStateFlow.value.activeUser?.id == forUserId
        if (!stillActive()) {
            onDone()
            return
        }
        val uid = forUserId!!
        synchronized(weekStartLatestChoice) { weekStartLatestChoice[uid] = day }
        scope.launch {
            try {
                weekStartSaveMutex.withLock {
                    // Take the pending choice and retire it, so a later queued save can't replay an
                    // already stored choice over a newer write to this profile. None left: an earlier
                    // queued save already stored the latest tap.
                    val latest = synchronized(weekStartLatestChoice) { weekStartLatestChoice.remove(uid) }
                    if (latest == null || !stillActive()) return@withLock
                    try {
                        localEngine.updateUser(uid, weekStart = latest)?.let { updated ->
                            updateUserInState(updated)
                            emitLocalBroadcast("user_updated") {
                                put("user", SwonalJson.encodeToJsonElement(User.serializer(), updated))
                            }
                            notifyDirtySync()
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A failed write (e.g. SQLite) must not escape the scope and end the kiosk;
                        // the row then shows what is actually stored.
                        runCatching { android.util.Log.w("SwonalRepo", "Week start save failed: ${e.message}", e) }
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(e.message ?: "Failed to save week start"))
                    }
                }
            } finally {
                onDone()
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

    /**
     * Saves [packId] as the theme pack of [forUserId], the lifter the settings card shows (kiosk only,
     * not synced). Applies at once, like an accent change: the main screen and every dialog re-resolve
     * the palette. [packId] is a built-in's or a usable library theme's. Refused (false) while the kiosk
     * is locked, with no lifter active, once another lifter is active (a Work-In rotation or a switch
     * since the card was drawn), or for any other id.
     */
    fun setThemePack(forUserId: String?, packId: String): Boolean {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return false
        val uid = ui.activeUser?.id ?: return false
        if (forUserId != uid) return false
        val pack = ThemePacks.byIdOrNull(packId)
            ?: ui.themeLibrary.firstOrNull { it.id == packId }?.pack
            ?: return false
        prefs.setThemePackId(uid, pack.id)
        _uiStateFlow.update {
            val next = if (pack.id == ThemePacks.CLASSIC_ID) it.themePackByUser - uid else it.themePackByUser + (uid to pack.id)
            it.copy(themePackByUser = next)
        }
        return true
    }

    /** The household theme library on this kiosk's database (see [DbThemeLibraryStore]). */
    val themeLibraryStore: DbThemeLibraryStore by lazy { DbThemeLibraryStore(localDb) }

    // Each stored pack text's parse result, so a refresh only re-validates what changed.
    private val themeParseCache = java.util.concurrent.ConcurrentHashMap<String, ThemePackParseResult>()

    /**
     * Reads the library from this kiosk's database and publishes it, each theme re-validated with
     * this app's codec. When the active lifter's selected theme changed (an update, a deletion, a
     * theme that no longer passes), the palette key changes and the main screen applies it in place,
     * the same way a pick from the picker does.
     */
    suspend fun refreshThemeLibrary() {
        // Overlapping refreshes are numbered in the order they start (see the publish below).
        val mine = themeRefreshSeq.incrementAndGet()
        val snapshot = runCatching { localDb.themeLibrarySnapshot() }.getOrNull() ?: return
        val entries = withContext(Dispatchers.Default) {
            val live = snapshot.themes.filter { !it.deleted }
            themeParseCache.keys.retainAll(live.mapNotNull { it.json }.toSet())
            live.mapNotNull { record ->
                ThemeLibraryEntry.of(record) { json -> themeParseCache.getOrPut(json) { ThemePackCodec.parse(json) } }
            }
        }
        synchronized(themeRefreshSeq) {
            // Publish unless a refresh started later already published: an older read never replaces
            // a newer one, and a later refresh that failed to read doesn't hold this one back.
            if (mine < themePublishedSeq) return
            themePublishedSeq = mine
            _uiStateFlow.update { if (it.themeLibrary == entries) it else it.copy(themeLibrary = entries) }
        }
    }

    private val themeRefreshSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var themePublishedSeq = 0L

    /** After the library changed here or was fetched from the home server: publish it and tell the local Companion. */
    suspend fun onThemeLibraryChanged(revision: Long) {
        refreshThemeLibrary()
        emitLocalBroadcast("themes_updated") { put("revision", revision) }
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
                // Resolved and declared as the attachment of the step shown, under the lock its sends
                // take: a step change can't land between reading the step and applying its attachment.
                if (saved) synchronized(telemetryLock) {
                    val ui = _uiStateFlow.value
                    // Only when it changes the current exercise's attachment, so a default that does
                    // not apply here never overrides an attachment the lifter picked by hand.
                    val accessoryAfter = ui.activeAccessory
                    if (ui.activeUser?.id == uid && accessoryAfter != null && accessoryAfter != accessoryBefore &&
                        motorAccessoryGate.applyIfUnchangedSince(accessoryAfter, gateGeneration)
                    ) {
                        noteGateAttachment(accessoryAfter)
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

    /**
     * After the demo video setting of [userId] was stored (the embedded PATCH /users/:id/demo-pip):
     * shown on screen if that lifter is active, and broadcast as [setShowDemoPip] does.
     */
    internal fun publishDemoPip(userId: String, enabled: Boolean) {
        _uiStateFlow.update { if (it.activeUser?.id == userId) it.copy(showDemoPip = enabled) else it }
        emitLocalBroadcast("demo_pip_updated") {
            put("userId", userId)
            put("enabled", enabled)
        }
    }

    /**
     * Saves [userId]'s workout-screen layout with their profile (synced, last writer wins). Cards and
     * modes this version can't show, set by a newer kiosk or Companion, are kept ([WorkoutLayoutCodec.encode]),
     * also when [layout] is the default; only [resetWorkoutLayout] clears them. The screen only re-lays itself out with the weight
     * off ([com.swonal.kiosk.model.WorkoutLayoutGate]); a change made mid-set waits.
     */
    fun setWorkoutLayout(userId: String?, layout: WorkoutLayout) {
        if (_uiStateFlow.value.authRequired || userId.isNullOrBlank()) return
        saveScreenPrefs(userId, layout) { stored -> WorkoutLayoutCodec.encode(layout, stored) }
    }

    /** The Reset button: today's screen, clearing cards and modes this version can't show too. */
    fun resetWorkoutLayout(userId: String?) {
        if (_uiStateFlow.value.authRequired || userId.isNullOrBlank()) return
        saveScreenPrefs(userId, WorkoutLayout.DEFAULT) { WorkoutLayoutCodec.encode(WorkoutLayout.DEFAULT) }
    }

    /**
     * Stores a Workout Screen value from the Companion (the embedded API) for [userId] as it is, cards
     * this version doesn't know included. Returns once the save is done: false if it isn't a Workout
     * Screen value within [WorkoutLayoutCodec.MAX_CHARS] (as the server) or wasn't stored. The request
     * itself was authenticated by the API.
     */
    suspend fun setScreenPrefsFromApi(userId: String, raw: String): Boolean {
        val value = WorkoutLayoutCodec.normalizeWire(raw, WorkoutLayoutCodec.MAX_CHARS) ?: return false
        return saveScreenPrefs(userId, WorkoutLayoutCodec.decode(value)) { value }.await()
    }

    /**
     * Shows [layout] for [userId] at once (Settings reads it back straight away) and saves [choice] of the
     * stored value; serialized saves each write the latest choice, so the last edit wins. Then tells this
     * kiosk's Companion clients and pushes the profile.
     */
    private fun saveScreenPrefs(userId: String, layout: WorkoutLayout, choice: (String?) -> String): kotlinx.coroutines.Deferred<Boolean> {
        val thisEdit = synchronized(screenPrefsEdits) {
            val edit = (screenPrefsEdits[userId] ?: 0L) + 1L
            screenPrefsEdits[userId] = edit
            screenPrefsPendingSaves[userId] = (screenPrefsPendingSaves[userId] ?: 0) + 1
            screenPrefsLatestChoice[userId] = choice
            publishWorkoutLayout(userId, layout)
            edit
        }
        return scope.async {
            try {
                val stored = screenPrefsSaveMutex.withLock {
                    val latest = synchronized(screenPrefsEdits) { screenPrefsLatestChoice[userId] } ?: choice
                    val saved = runCatchingCancellable { localEngine.updateScreenPrefsJson(userId, latest) }.getOrNull()
                    if (saved == null) {
                        // Not stored (no such profile, or the database failed): show what is stored, unless a newer
                        // choice was made since, whose own save comes after this one.
                        val stored = runCatchingCancellable { localEngine.getScreenPrefsJson(userId) }.getOrNull()
                        synchronized(screenPrefsEdits) {
                            if (screenPrefsEdits[userId] == thisEdit) publishWorkoutLayout(userId, WorkoutLayoutCodec.decode(stored))
                        }
                        return@withLock false
                    }
                    emitLocalBroadcast("screen_prefs_updated") {
                        put("userId", userId)
                        WorkoutLayoutCodec.wireObjectOrNull(saved)?.let { put("screenPrefs", it) }
                    }
                    afterScreenPrefsWriteForTest?.invoke()
                    notifyDirtySync()
                    true
                }
                stored
            } finally {
                val lastSave = synchronized(screenPrefsEdits) {
                    val stillSaving = (screenPrefsPendingSaves[userId] ?: 1) - 1
                    if (stillSaving > 0) screenPrefsPendingSaves[userId] = stillSaving else screenPrefsPendingSaves.remove(userId)
                    stillSaving <= 0
                }
                // A refresh during the save kept the choice shown, though a sync pull may have stored a newer
                // layout by then: read what is stored once no save is left.
                if (lastSave) refreshScreenPrefs()
            }
        }
    }

    private fun publishWorkoutLayout(userId: String, layout: WorkoutLayout) {
        _uiStateFlow.update { st ->
            st.copy(
                workoutLayoutByUser = if (layout.isDefault) st.workoutLayoutByUser - userId else st.workoutLayoutByUser + (userId to layout)
            )
        }
    }

    /**
     * Reads every lifter's stored layout into [KioskUiState.workoutLayoutByUser] (after a start, a sync
     * pull, a restore). A choice still being saved when the read began, or made during it, stays shown
     * over the (possibly older) stored value, as in [refreshAutoCompleteSettings].
     */
    internal suspend fun refreshScreenPrefs() {
        val (editsBefore, savingBefore) = synchronized(screenPrefsEdits) {
            HashMap(screenPrefsEdits) to HashSet(screenPrefsPendingSaves.keys)
        }
        val stored = runCatchingCancellable { localEngine.screenPrefsJsonByUser() }.getOrNull() ?: return
        afterScreenPrefsReadForTest?.invoke()
        synchronized(screenPrefsEdits) {
            _uiStateFlow.update { state ->
                val merged = HashMap<String, WorkoutLayout>()
                for ((uid, raw) in stored) {
                    val layout = WorkoutLayoutCodec.decode(raw)
                    if (!layout.isDefault) merged[uid] = layout
                }
                for (uid in screenPrefsEdits.keys) {
                    if (uid in savingBefore || editsBefore[uid] != screenPrefsEdits[uid]) {
                        val shown = state.workoutLayoutByUser[uid]
                        if (shown == null) merged.remove(uid) else merged[uid] = shown
                    }
                }
                state.copy(workoutLayoutByUser = merged)
            }
        }
    }

    /** Unit tests only: runs in a layout save once it is stored, before the save counts as done. */
    @Volatile
    internal var afterScreenPrefsWriteForTest: (suspend () -> Unit)? = null

    /** Unit tests only: runs in [refreshScreenPrefs] after its read, before it publishes. */
    @Volatile
    internal var afterScreenPrefsReadForTest: (suspend () -> Unit)? = null

    fun cycleTelemetryDisplayMode() {
        val next = _uiStateFlow.value.telemetryDisplayMode.next()
        prefs.telemetryDisplayMode = next
        _uiStateFlow.update { it.copy(telemetryDisplayMode = next) }
    }

    /** [userId]'s Auto-Adjust "First Set Only" setting (kiosk-only; Off by default and for no lifter). */
    fun isAutoAdjustFirstSetOnly(userId: String?): Boolean = userId != null && prefs.isAutoAdjustFirstSetOnly(userId)

    /**
     * Saves Auto-Adjust "First Set Only" for [forUserId], the lifter the settings card shows. Refused (false)
     * while the kiosk is locked, with no lifter active, or once another lifter is active (a Work-In rotation
     * or a switch since the card was drawn). Kept when Auto-Adjust itself is turned off.
     */
    fun setAutoAdjustFirstSetOnly(enabled: Boolean, forUserId: String?): Boolean {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return false
        val uid = ui.activeUser?.id ?: return false
        if (forUserId != uid) return false
        prefs.setAutoAdjustFirstSetOnly(uid, enabled)
        return true
    }

    /** [userId]'s "Keep Weight Changes" setting (kiosk-only; Off by default and for no lifter). */
    fun isKeepWeightChanges(userId: String?): Boolean = userId != null && prefs.isKeepWeightChanges(userId)

    /** Saves "Keep Weight Changes" for [forUserId], refused (false) as [setAutoAdjustFirstSetOnly] is. */
    fun setKeepWeightChanges(enabled: Boolean, forUserId: String?): Boolean {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return false
        val uid = ui.activeUser?.id ?: return false
        if (forUserId != uid) return false
        prefs.setKeepWeightChanges(uid, enabled)
        return true
    }

    fun setAutoAdjustWeights(enabled: Boolean) {
        if (_uiStateFlow.value.authRequired) return
        val uid = _uiStateFlow.value.activeUser?.id ?: return
        autoAdjustDesired[uid] = PendingAutoAdjust(autoAdjustToggleVersion.incrementAndGet(), enabled)
        publishAutoAdjustSetting(uid)
        // Known now: an AUTO step held until it was loads by it
        loadAutoWeightHeldFor(uid)
        // Only on the screen of the lifter who tapped: a Work-In rotation meanwhile must not show their toggle as
        // the next lifter's (the save still goes to [uid])
        _uiStateFlow.update { if (it.activeUser?.id == uid) it.copy(autoAdjustWeights = enabled) else it }
        scope.launch {
            // Writes happen one at a time and always store the latest toggle, so rapid taps can't land
            // out of order
            autoAdjustWriteMutex.withLock {
                var latest = autoAdjustDesired[uid] ?: return@withLock
                beforeAutoAdjustSaveForTest?.invoke()
                repeat(AUTO_ADJUST_WRITE_ATTEMPTS) { attempt ->
                    if (attempt > 0) {
                        delay(AUTO_ADJUST_RETRY_MS)
                        // The newest toggle is the one written
                        latest = autoAdjustDesired[uid] ?: return@withLock
                    }
                    if (runCatchingCancellable { localEngine.setAutoAdjustWeights(uid, latest.enabled) }.isSuccess) {
                        synchronized(autoAdjustKnown) {
                            autoAdjustKnown[uid] = latest.enabled
                            autoAdjustSavedVersion[uid] = latest.version
                        }
                        autoAdjustDesired.remove(uid, latest)
                        return@withLock
                    }
                }
                // Not saved: show what is really stored, unless the lifter tapped again meanwhile. Removed only
                // if it is still this exact tap (not merely the same ON/OFF value): a newer tap stays pending
                // for its own save. publishAutoAdjustFor also drops a read that a newer toggle or lifter overtook.
                if (autoAdjustDesired.remove(uid, latest)) {
                    publishAutoAdjustSetting(uid)
                    publishAutoAdjustFor(uid)
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("Couldn't save Auto-Adjust Weights"))
                }
            }
        }
    }

    /**
     * Turns [forUserId]'s Silent Mode on or off. Refused (false) while the kiosk is locked, with no active lifter,
     * or when [forUserId] is no longer the active lifter (Settings was opened for a lifter a Work-In rotation or a
     * profile switch has since replaced). Stored in this kiosk's preferences only, then published.
     */
    fun setSilentMode(enabled: Boolean, forUserId: String?): Boolean {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return false
        val uid = ui.activeUser?.id ?: return false
        if (forUserId != uid) return false
        prefs.setSilentMode(uid, enabled)
        _uiStateFlow.update {
            it.copy(
                silentModeByUser = it.silentModeByUser + (uid to enabled),
                silentModeRevision = it.silentModeRevision + 1
            )
        }
        return true
    }

    /** Each of [users]' Silent Mode setting, read from preferences (Off when never set). */
    private fun silentModeFor(users: List<User>): Map<String, Boolean> =
        users.associate { it.id to prefs.isSilentMode(it.id) }

    fun toggleSoundMuted() {
        val next = !_uiStateFlow.value.soundMuted
        prefs.soundMuted = next
        _uiStateFlow.update { it.copy(soundMuted = next) }
    }

    fun setDeveloperMode(enabled: Boolean) {
        prefs.developerMode = enabled
        _uiStateFlow.update { it.copy(developerMode = enabled) }
    }

    /**
     * Publishes a saved profile, unless the copy on screen is already newer (e.g. a refresh
     * published a later sync winner before this save's callback ran).
     */
    internal fun updateUserInState(updated: User) {
        // Noted before the copy reaches the screen, so a refresh whose read began earlier sees it.
        noteUserSaved(updated.id, userSaveSeq.incrementAndGet())
        _uiStateFlow.update { st ->
            st.copy(users = st.users.map { if (it.id == updated.id && !isNewerRevision(it, updated)) updated else it })
        }
    }

    /**
     * Notes [seq] as [userId]'s latest published save. Two saves of one profile can reach here in
     * either order (they run on the IO scope), so the higher sequence is kept: a late callback
     * lowering it would hide the newer save from a refresh whose mark falls between the two.
     */
    internal fun noteUserSaved(userId: String, seq: Long) {
        synchronized(userSavedAtSeq) { userSavedAtSeq[userId] = maxOf(userSavedAtSeq[userId] ?: 0L, seq) }
    }

    internal fun userSaveMark(): Long = userSaveSeq.get()

    /** The profiles a save was published for after [mark]. */
    internal fun usersSavedSince(mark: Long): Set<String> =
        synchronized(userSavedAtSeq) { userSavedAtSeq.filterValues { it > mark }.keys.toSet() }

    /**
     * True when [a]'s revision is strictly newer than [b]'s. A profile's updatedAt is its stored
     * `updated_at_ms` (see SwonalDatabase.readUserFromRow), the revision sync and restore compare.
     */
    private fun isNewerRevision(a: User, b: User): Boolean {
        val aRev = IsoTime.parseUtcMs(a.updatedAt, Long.MIN_VALUE)
        return aRev != Long.MIN_VALUE && aRev > IsoTime.parseUtcMs(b.updatedAt, Long.MIN_VALUE)
    }

    /**
     * The users a refresh publishes: the rows it read ([fresh]). The on-screen copy ([current]) is
     * kept only for a profile with a save published while the refresh was reading
     * ([savedDuringRead]) and a newer revision than the row read, so a snapshot taken just before
     * the save can't undo it. Otherwise the database row is published, even an older one (e.g. a
     * first sync import that replaced an untouched local profile), and so is a newer row the
     * database already holds (e.g. a later sync winner). A tie or an unreadable time takes the row.
     */
    internal fun mergeRefreshedUsers(fresh: List<User>, current: List<User>, savedDuringRead: Set<String>): List<User> {
        if (current.isEmpty() || savedDuringRead.isEmpty()) return fresh
        val currentById = current.associateBy { it.id }
        return fresh.map { u ->
            val c = currentById[u.id]?.takeIf { it.id in savedDuringRead } ?: return@map u
            if (isNewerRevision(c, u)) c else u
        }
    }

    // --- Workouts, Routines, Sets & Rest Timer ---

    fun startWorkoutTemplate(template: WorkoutTemplate, resumeId: String? = null) {
        startWorkoutTemplateInternal(template, resumeId, null)
    }

    internal fun exerciseSelectionGeneration(): Long = exerciseChangeSeq.get()

    internal fun startWorkoutTemplateIfCurrent(template: WorkoutTemplate, generation: Long, resumeId: String? = null): Boolean =
        startWorkoutTemplateInternal(template, resumeId, generation)

    private fun startWorkoutTemplateInternal(template: WorkoutTemplate, resumeId: String?, generation: Long?): Boolean {
        if (_uiStateFlow.value.let { it.authRequired || (generation != null && it.authChecking) }) return false
        val blocks = template.blocks.ifEmpty {
            runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(template.blocksJson) }
                .getOrDefault(emptyList())
        }
        return startWorkoutFromBlocks(
            templateId = template.id.takeIf { it.isNotBlank() },
            templateName = template.name,
            blocks = blocks,
            preferredUserId = template.userId.takeIf { it.isNotBlank() }, resumeId = resumeId, expectedGeneration = generation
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

    /**
     * Starts the queued workout. [disengage] false is for a remote client (the embedded API): it
     * never turns the weight off, so while the weight may be on ([loadBlockedNow], a motor is
     * expected and no fresh frame reads it off: [motorFramesStale], or the daemon reports its motor
     * board link down while a motor is expected: [heldForBoardLink]) it doesn't start and stays queued.
     */
    fun startQueuedWorkout(disengage: Boolean = true) {
        if (_uiStateFlow.value.authRequired) return
        val queued = _uiStateFlow.value.sessionState.queuedWorkout ?: return
        // Already started: a second tap would start it again over the first. Checked again as the
        // start applies. Still being admitted, the banner may still show it: that start clears it
        // once admitted. Admitted, it is shown again only because the server re-sent it (the
        // clear never reached the server, its socket being down), so it is cleared again here,
        // and the server told again, rather than the tap doing nothing.
        val clearAgain = synchronized(telemetryLock) {
            when {
                queuedStartAdmitting == queued -> return
                queued in admittedQueuedStarts -> clearStartedQueuedWorkoutLocked(queued)
                else -> null
            }
        }
        if (clearAgain != null) {
            if (clearAgain) sendQueuedWorkoutClear(queued)
            return
        }
        afterStartQueuedCheckForTest?.invoke()
        // Cleared only once it has started and its session is admitted: a start refused under load
        // leaves it queued to try again.
        startWorkoutFromBlocks(
            templateId = queued.templateId.takeIf { it.isNotBlank() },
            templateName = queued.templateName,
            blocks = queued.blocks,
            preferredUserId = queued.userId.takeIf { it.isNotBlank() },
            disengage = disengage,
            queued = queued
        )
    }

    /** Unit tests only: runs in [startQueuedWorkout] once its check passed, before its start is asked for; no locks held. */
    @Volatile
    internal var afterStartQueuedCheckForTest: (() -> Unit)? = null

    /**
     * The queued workout whose start has applied and whose session admission is still being
     * written: Start Queued ignores it meanwhile. Set in the start's locked step, cleared once the
     * admission is written or has failed. Guarded by [telemetryLock].
     */
    private var queuedStartAdmitting: QueuedWorkoutPayload? = null

    /**
     * The session of [queuedStartAdmitting]'s start, set with it; null once another workout start
     * or session is made active, or that session's finish failed (it is put away unadmitted).
     * Guarded by [telemetryLock].
     */
    private var queuedStartAdmittingSessionId: String? = null

    /**
     * A set or a finish admitted [queuedStartAdmittingSessionId] while the start's own admission
     * was still being written ([onSessionAdmitted]): if that write fails, the start counts as
     * admitted all the same ([finishQueuedStart]). Guarded by [telemetryLock].
     */
    private var queuedStartAdmittedMeanwhile = false

    /**
     * The last few queued workouts whose start was admitted and so left the queue, oldest first.
     * Each queuing has its own [QueuedWorkoutPayload.queuedAt], so a start of an equal payload is a
     * start of that same queuing: a Start Queued tap that read it before it left the queue and gets
     * to its start only afterwards doesn't start it again. More than one: an older start's
     * admission can end after a newer one's, and must not make the kiosk forget the newer one.
     * Guarded by [telemetryLock].
     */
    private val admittedQueuedStarts = ArrayDeque<QueuedWorkoutPayload>()

    /**
     * Notes [queued]'s start as admitted ([admittedQueuedStarts]): false if it already was. Under
     * [telemetryLock].
     */
    private fun noteQueuedStartAdmittedLocked(queued: QueuedWorkoutPayload): Boolean {
        if (queued in admittedQueuedStarts) return false
        admittedQueuedStarts.addLast(queued)
        while (admittedQueuedStarts.size > MAX_ADMITTED_QUEUED_STARTS) admittedQueuedStarts.removeFirst()
        return true
    }

    /**
     * Whether [queued]'s start already applied: being admitted ([queuedStartAdmitting]) or admitted
     * ([admittedQueuedStarts]). Checked by Start Queued and again in the start's locked step, so a
     * tap that passed the first check just as another start of it applied starts nothing. Not the
     * queue itself: a workout queued after a start was asked for doesn't refuse that start. Under
     * [telemetryLock].
     */
    private fun queuedStartTakenLocked(queued: QueuedWorkoutPayload): Boolean =
        queuedStartAdmitting == queued || queued in admittedQueuedStarts

    /** A started queued workout ([queued]) whose session ([sessionId]) admission failed. */
    private class UnadmittedQueuedStart(val queued: QueuedWorkoutPayload, val sessionId: String)

    /**
     * The started queued workout whose session admission failed while it is still the active
     * session (or one its finish, still saving, left): it stays queued until a set or a finish
     * admits that session ([onSessionAdmitted]), then leaves the queue as an admitted start does. Dropped once another workout start or
     * session is made active, or the session's finish fails (put away without admission), and on
     * [stop]. Guarded by [telemetryLock].
     */
    private var unadmittedQueuedStart: UnadmittedQueuedStart? = null

    /**
     * Ends [started]'s start once its session's ([sessionId]) admission was written ([admitted]) or
     * failed: only an admitted one leaves the queue. Cleared earlier, a kiosk stopping before the
     * admission would lose both the queued request (the server drops it) and the workout (the next
     * launch's sweep drops its still-prepared, empty session). One whose admission failed stays
     * queued while it runs ([unadmittedQueuedStart]), until its first set or its finish admits the
     * session; if neither does, the lifter can start it again. A set or finish that admitted the
     * session while that write was still in flight ([queuedStartAdmittedMeanwhile]) already did.
     */
    private fun finishQueuedStart(started: QueuedWorkoutPayload, sessionId: String?, admitted: Boolean) {
        val clearedAll = synchronized(telemetryLock) {
            var admittedNow = admitted
            // Still this start's session: no other workout or session was made active since, and no
            // finish of it failed. A finish that went ahead may have made it inactive already.
            var stillItsSession = false
            if (queuedStartAdmitting === started) {
                stillItsSession = sessionId != null && queuedStartAdmittingSessionId == sessionId
                if (stillItsSession && queuedStartAdmittedMeanwhile) admittedNow = true
                queuedStartAdmitting = null
                queuedStartAdmittingSessionId = null
                queuedStartAdmittedMeanwhile = false
            }
            if (!admittedNow) {
                // Only while it is still its session: one already replaced is put away. A finish
                // still saving admits it once saved ([onSessionAdmitted]).
                if (stillItsSession) unadmittedQueuedStart = UnadmittedQueuedStart(started, sessionId!!)
                return
            }
            // A set or finish that admitted it meanwhile already cleared it ([onSessionAdmitted]).
            if (!noteQueuedStartAdmittedLocked(started)) return
            clearStartedQueuedWorkoutLocked(started)
        }
        if (clearedAll) sendQueuedWorkoutClear(started)
    }

    /**
     * [sessionId] was admitted by a set saved to it or its completion (the engine's `set_logged` or
     * `workout_completed`, with no lock held): a started queued workout whose own admission failed
     * on that session leaves the queue now, as in [finishQueuedStart].
     */
    private fun onSessionAdmitted(sessionId: String) {
        val started = synchronized(telemetryLock) {
            // The start's own admission is still being written: this one already admitted the
            // session, so it leaves the queue now, not when that write ends (another start before
            // then would put the session away and forget this admission).
            val admitting = queuedStartAdmitting
            if (admitting != null && queuedStartAdmittingSessionId == sessionId) {
                queuedStartAdmittedMeanwhile = true
                if (!noteQueuedStartAdmittedLocked(admitting)) return
                return@synchronized admitting.takeIf { clearStartedQueuedWorkoutLocked(it) }
            }
            val pending = unadmittedQueuedStart?.takeIf { it.sessionId == sessionId } ?: return
            unadmittedQueuedStart = null
            noteQueuedStartAdmittedLocked(pending.queued)
            pending.queued.takeIf { clearStartedQueuedWorkoutLocked(it) }
        } ?: return
        sendQueuedWorkoutClear(started)
    }

    /**
     * [sessionId] (any session if null) is put away unadmitted: drops [unadmittedQueuedStart] for
     * it, and a start still being admitted on it no longer counts it as its session
     * ([queuedStartAdmittingSessionId]), so a later set of it clears no queued workout. Under
     * [telemetryLock].
     */
    private fun dropUnadmittedQueuedStartLocked(sessionId: String? = null) {
        if (sessionId == null || unadmittedQueuedStart?.sessionId == sessionId) unadmittedQueuedStart = null
        if (sessionId == null || queuedStartAdmittingSessionId == sessionId) {
            queuedStartAdmittingSessionId = null
            queuedStartAdmittedMeanwhile = false
        }
    }

    /**
     * Clears the queued workout [started] (whose session is admitted), but only while it is still
     * the one queued: a workout another client queued after this start was asked for (the router
     * only queues one while no routine is shown or a start is on its way) is newer, and stays
     * queued, in the engine, on screen and on the server. The engine's and the kiosk's copies are
     * each checked and cleared in one step under [telemetryLock] (held by the caller; the engine's
     * state lock inside it). True if neither holds another workout: only then is the server told,
     * with [sendQueuedWorkoutClear] once the lock is released.
     */
    private fun clearStartedQueuedWorkoutLocked(started: QueuedWorkoutPayload): Boolean {
        val engineCleared = localEngine.clearQueuedWorkoutIf(started)
        var uiCleared = false
        _uiStateFlow.update {
            val q = it.sessionState.queuedWorkout
            uiCleared = q == null || q == started
            if (q == started) it.copy(sessionState = it.sessionState.copy(queuedWorkout = null)) else it
        }
        return engineCleared && uiCleared
    }

    /**
     * Tells the server [started] left the queue, naming it ([QueuedWorkoutPayload.queuedAt]): it may
     * have queued a newer one whose broadcast hasn't reached the kiosk yet, and keeps that one.
     */
    private fun sendQueuedWorkoutClear(started: QueuedWorkoutPayload) {
        sendWs(buildJsonObject {
            put("type", "clear_queued_workout")
            if (started.queuedAt.isNotBlank()) put("queuedAt", started.queuedAt)
        })
    }

    fun clearQueuedWorkout() {
        localEngine.clearQueuedWorkout()
        sendWs(buildJsonObject { put("type", "clear_queued_workout") })
        _uiStateFlow.update {
            it.copy(sessionState = it.sessionState.copy(queuedWorkout = null))
        }
    }

    /**
     * @param disengage false for a remote client's start: it never turns the weight off. While the
     *   weight may be on ([loadBlockedNow], a motor is expected and no fresh frame reads it off:
     *   [motorFramesStale], or the daemon reports its motor board link down while a motor is
     *   expected: [heldForBoardLink], as for [createSessionUnlessLoaded]) it returns before claiming
     *   [exerciseChangeSeq], so it doesn't supersede a change the kiosk asked for either; checked
     *   again before its session is made and under [telemetryLock] as it applies. A weight refused
     *   after its attachment went out doesn't turn the weight off either: it stays owed. A remote
     *   start refused at any of these checks shows nothing on the kiosk: it stays queued.
     * @param queued the queued workout this starts, if any: it leaves the queue once the start's
     *   session admission is written ([finishQueuedStart]), or, if that write failed, once a set or
     *   a finish admits the session ([onSessionAdmitted]). Not applied once that same workout's
     *   start applied and is being admitted or was admitted ([queuedStartTakenLocked]).
     */
    private fun startWorkoutFromBlocks(
        templateId: String?,
        templateName: String,
        blocks: List<WorkoutBlock>,
        preferredUserId: String?,
        disengage: Boolean = true,
        queued: QueuedWorkoutPayload? = null,
        resumeId: String? = null,
        expectedGeneration: Long? = null
    ): Boolean {
        if (!Units.validProgramTargets(blocks)) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Routine has invalid program targets"))
            return false
        }
        // One-side moves run each set as Side 1 and Side 2 (unless the item says otherwise).
        val steps = Units.flattenTemplateBlocks(blocks, Units.oneSideLookup(_uiStateFlow.value.exercises))
        if (steps.isEmpty()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Routine has no exercise steps"))
            return false
        }
        if (preferredUserId == null && _uiStateFlow.value.activeUser == null) return false
        // A remote start can't take the weight shown as off while a motor is expected and its frames
        // went stale (a stalled stream, or none yet this run), or report the board link down. The
        // kiosk's own start is unchanged.
        val remoteBlocked = { !disengage && (heldForBoardLink() || motorFramesStale(monotonicNowMs())) }
        if (!disengage && (loadBlockedNow() || remoteBlocked())) return false
        // A queued workout's start claims its request in one step with the check that this workout
        // hasn't started already: a repeat tap refused only later would still have superseded a
        // start asked for meanwhile (another queued workout's), and neither would apply.
        val request = if (queued == null) {
            if (expectedGeneration == null) exerciseChangeSeq.incrementAndGet()
            else if (exerciseChangeSeq.compareAndSet(expectedGeneration, expectedGeneration + 1)) expectedGeneration + 1
            else return false
        } else synchronized(telemetryLock) {
            if (queuedStartTakenLocked(queued)) return false
            exerciseChangeSeq.incrementAndGet()
        }
        scope.launch {
            // Never change the exercise under load: turn the weight off first (not for a remote
            // start), and start only once it reads off. Not if another start, step or pick has been
            // asked for since. Checked before the session is created, so a start that can't apply
            // doesn't create one.
            if (disengage && loadBlockedNow()) {
                disableWeightForChange()
            }
            if (exerciseChangeSeq.get() != request) return@launch
            if (loadBlockedNow() || remoteBlocked()) {
                // A remote start says nothing on the kiosk: the phone was refused, not the lifter.
                if (disengage) _effectsFlow.tryEmit(KioskEffect.ShowMessage(changeRefusedMessage(null)))
                return@launch
            }
            // A removed lifter's routine or queued workout runs for the active lifter: no session is
            // logged to a deleted profile. Asked of the database, as the listed lifters can lag a sync.
            val uid = preferredUserId?.takeIf { id ->
                runCatchingCancellable { localEngine.findUser(id) != null }.getOrDefault(true)
            } ?: _uiStateFlow.value.activeUser?.id ?: return@launch
            // Saved, but neither it nor its lifter is made active (or listed, or queued for sync)
            // until the start applies: applyExerciseChange activates them in its locked step, just
            // before the routine is shown. Until then the screen, the session mirror and a set
            // logged meanwhile all keep the workout and lifter shown.
            fun mayResume(): Boolean {
                val ui=_uiStateFlow.value
                return ui.activeUser?.id==uid && !ui.authRequired && !ui.sessionState.partnerModeEnabled &&
                    ui.sessionState.activeSessionId==null && ui.routineSteps.isEmpty() && workoutScreenMayChange()
            }
            var initialIndex=0
            val prepared = if(resumeId==null) runCatching { localEngine.prepareSession(uid, templateId) }.getOrNull()
            else {
                val session=localEngine.db.getSessionWithLogs(resumeId)
                val logs=session?.setLogs.orEmpty()
                if(!mayResume() || session==null || session.completedAt!=null || session.userId!=uid ||
                    session.templateId!=templateId || logs.isEmpty() || logs.size>=steps.size ||
                    logs.withIndex().any { (i,l) -> l.stepIndex!=i || l.exerciseId!=steps[i].exerciseId || l.side!=steps[i].side ||
                        (l.userId.isNotEmpty() && l.userId!=uid) }) {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("Cannot resume this session. Check the routine and trainer connection."))
                    return@launch
                }
                initialIndex=logs.size
                // Resumed on a set's Side 2: its Side 1 still counts for Auto-Adjust, with the lift noted for it
                // (its safety cutout, and whether it was the first set) when it was logged in this run
                logs.last().takeIf { it.side == 1 }?.let { side1 ->
                    synchronized(telemetryLock) {
                        val step = steps[logs.lastIndex]
                        val noted = loggedSideOnes[sideOneKey(uid, step)]?.takeIf { it.sessionId == session.id }
                        loggedSideOnes[sideOneKey(uid, step)] =
                            LoggedSideOne(session.id, step, noted?.goalReps ?: side1.repsCompleted, noted?.liftId ?: 0L)
                    }
                }
                LocalWorkoutEngine.PreparedSession(session,localEngine.db.getUserById(uid) ?: return@launch)
            }
            val step0 = steps[initialIndex]
            var sendResult = MotorSend.SENT
            // Refused because this queued workout's start already applied (in its locked step).
            var alreadyStarted = false
            // The tracker's generation once this start ended the set shown (in its locked step).
            var resetGen = -1L
            val applied = try {
                afterWorkoutSessionCreatedForTest?.invoke()
                // The routine may belong to a lifter who isn't active yet; their default must be loaded
                // before the first step resolves its attachment.
                loadPreferredAccessories(listOf(uid))
                // Auto-Adjust, read here: the send below runs under telemetryLock and can't wait for the database
                val prs0 = if (step0.autoWeight && (autoAdjustFor(uid) || step0.programLoadPct != null)) {
                    runCatchingCancellable { localEngine.getPrs(uid) }.getOrNull()
                } else null
                val ex0 = _uiStateFlow.value.exercises.firstOrNull { it.id == step0.exerciseId }
                // Sending the first step's attachment and weight and then publishing the routine are one
                // unit under telemetryLock (applyExerciseChange), shared with step changes, a lifter
                // switch's commit and a finish, so a set-log finish of the previous routine either lands
                // first or sees this one and stands down. The attachment is the one the step uses for
                // the routine's lifter: the item's pick, then their default, then the exercise's own.
                applyExerciseChange(
                    request,
                    send = send@{
                        // Under telemetryLock with applyExerciseChange's weight check: a remote start's
                        // stale and board-link checks there too (before anything is sent, so nothing
                        // needs undoing).
                        if (remoteBlocked() || (resumeId!=null && !mayResume())) return@send false
                        // This queued workout already started (a tap that passed Start Queued's
                        // check just as it applied, also one that gets here only once that start
                        // was admitted and left the queue): it isn't started twice.
                        if (queued != null && queuedStartTakenLocked(queued)) {
                            alreadyStarted = true
                            return@send false
                        }
                        val accessory = ex0?.let { _uiStateFlow.value.accessoryFor(it, step0, uid) }
                        // A remote start never turns the weight off, also not for a weight refused after
                        // its attachment went out: that weight stays owed.
                        sendResult = sendAttachmentAndWeight(accessory, loadFor = step0.exerciseId, disengageIfRefused = disengage) {
                            setWeightTracked(
                                routineStepWeightLocked(uid, step0, prs0), step0.mode, step0.modifierPct,
                                allowWhileEngaged = false, owedIfLinkLost = false
                            )
                        }
                        sendResult == MotorSend.SENT
                    },
                    change = {
                        it.copy(
                            activeTemplateName = templateName,
                            routineSteps = steps,
                            currentStepIdx = initialIndex,
                            // A routine's steps carry their own side; Free Lift after it starts at Side 1
                            freeLiftSide = FreeLiftSide(),
                            activeExerciseId = step0.exerciseId,
                            sessionState = if (prepared != null) {
                                it.sessionState.copy(activeUserId = uid, activeSessionId = prepared.session.id)
                            } else it.sessionState.copy(activeUserId = uid)
                        )
                    },
                    beforeApply = { prepared?.let { localEngine.activatePreparedSession(it) } },
                    // The set shown ends in the same locked step that shows the routine: its held
                    // reps, its countdown and an open "No reps counted" prompt for it. Not later: a
                    // set counted, a prompt opened or a log claimed for step 0 after the routine is
                    // shown is the new set's, and must not be cleared (nor the previous workout's
                    // held reps logged into this one meanwhile, when step 0 has the same lifter
                    // and exercise, which keeps the set key). The tracker takes the new set key
                    // first, so the next frame doesn't end the set again.
                    onApplied = {
                        cancelAutoCompleteLocked()
                        setRepTracker.onSetKey(setKeyOf(_uiStateFlow.value))
                        resetSetRepsLocked()
                        resetGen = setRepTracker.generation
                        // The session a failed queued start left active, or one still being
                        // admitted, is put away unadmitted.
                        dropUnadmittedQueuedStartLocked()
                        if (queued != null) {
                            queuedStartAdmitting = queued
                            queuedStartAdmittingSessionId = prepared?.session?.id
                        }
                    }
                )
            } catch (e: CancellationException) {
                // Cancelled before it applied (the repository stopping): don't leave the hidden row.
                if (resumeId==null) prepared?.let { p ->
                    withContext(NonCancellable) { runCatching { localEngine.discardPreparedSession(p.session.id) } }
                }
                throw e
            }
            if (!applied) {
                // Superseded while the session was being prepared (that request applies itself), or
                // the weight came back on meanwhile (up to its attachment or weight send), or the
                // motor couldn't be reached, or the kiosk locked (no message then). Its session was
                // never made active, so there is nothing to put back: just drop it. A remote start
                // says nothing on the kiosk: the phone was refused, and the workout stays queued.
                if (prepared != null && resumeId==null) runCatching { localEngine.discardPreparedSession(prepared.session.id) }
                if (disengage && !alreadyStarted && exerciseChangeSeq.get() == request && !_uiStateFlow.value.authRequired) {
                    val msg = changeRefusedMessage(sendResult)
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
                }
                return@launch
            }
            // Active and shown: mark its session for sync (and History) and save the lifter for the
            // next launch, outside every lock. A failed save leaves the start in effect. A queued
            // workout leaves the queue only once its session is admitted (marked), and only if it
            // is still the one queued: one queued while the save waits is newer, and stays. A
            // start whose session couldn't be prepared stays queued too: nothing durable records
            // the workout (a set makes a session only once logged), so cleared now, a kiosk
            // stopping before then would lose it; the lifter can start it again. Cancelled (the
            // repository stopping), it stays queued. Whatever happens from here on, the start ends
            // (finishQueuedStart), so Start Queued never stays held off for it.
            var admitted = false
            try {
                // The board's counter too, before anything suspends, but only for the set this
                // start ended: once a newer set has begun, a late reset would zero the board under
                // its reps. The send only queues on the socket (as in logRemoteSet).
                synchronized(telemetryLock) { if (setRepTracker.generation == resetGen) resetBoardReps() }
                prepared?.let { p ->
                    saveAfterPublish("Workout start not fully saved") {
                        // Throws only if the mark failed: the lifter save logs its own failure.
                        localEngine.persistActiveUser(p)
                        admitted = true
                    }
                }
                if (queued != null) beforeQueuedStartEndsForTest?.invoke()
            } finally {
                if (queued != null) {
                    finishQueuedStart(queued, prepared?.session?.id, admitted)
                    afterQueuedStartEndsForTest?.invoke(queued)
                }
            }
            refreshOverload(uid, step0.exerciseId)
            notifyDirtySync()
            afterWorkoutStartedForTest?.invoke()
        }
        return true
    }

    /**
     * Unit tests only: runs in a workout start (the kiosk's own, or another client's
     * [createSessionUnlessLoaded]) just after its session is prepared (saved, not active), before
     * it applies.
     */
    @Volatile
    internal var afterWorkoutSessionCreatedForTest: (suspend () -> Unit)? = null

    /**
     * Unit tests only: runs in a queued workout's start once its session admission was written (or
     * failed) and its lifter saved, before the start ends ([finishQueuedStart]); no locks held.
     */
    @Volatile
    internal var beforeQueuedStartEndsForTest: (suspend () -> Unit)? = null

    /**
     * Unit tests only: runs in a queued workout's start (the workout it started) just after the
     * start ended ([finishQueuedStart] returned, its queue clear, if any, sent); no locks held.
     */
    @Volatile
    internal var afterQueuedStartEndsForTest: ((QueuedWorkoutPayload) -> Unit)? = null

    /** Unit tests only: the last [exerciseChangeSeq] request claimed. */
    internal fun exerciseChangeSeqForTest(): Long = exerciseChangeSeq.get()

    /** Unit tests only: sends [payload] on the server socket (as [sendWs]); false if not sent. */
    internal fun sendWsForTest(payload: JsonObject): Boolean = sendWs(payload)

    fun selectFreeExercise(exercise: Exercise) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val pr = ui.prs.firstOrNull { it.exerciseId == exercise.id }
        val suggested = if (pr != null && pr.maxWeightLb > 0) {
            (round((pr.maxWeightLb * 0.85) / 5.0) * 5.0)
                .coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
        } else null
        changeExerciseWhenWeightOff(
            change = {
                it.copy(
                    activeTemplateName = null,
                    routineSteps = emptyList(),
                    currentStepIdx = 0,
                    freeLiftSide = if (exercise.id == it.activeExerciseId) it.freeLiftSide else FreeLiftSide(),
                    activeExerciseId = exercise.id
                )
            },
            send = {
                // Its attachment as a free lift for the lifter shown now (their remembered one, else
                // their default, else the exercise's own), read as it is sent. So is the load: their
                // remembered Free Lift settings on it, else the suggestion ([freeLiftSettingsLocked]).
                val now = _uiStateFlow.value
                val settings = freeLiftSettingsLocked(now.activeUser?.id, exercise, suggested)
                sendAttachmentAndWeight(now.accessoryFor(exercise), loadFor = exercise.id) { sendFreeLiftLoad(settings) }
            },
            // Only a committed native selection supersedes the pending Companion classification.
            onApplied = { reducedProgramSet = null },
            afterChange = {
                resetReps()
                ui.activeUser?.id?.let { uid ->
                    scope.launch { refreshOverload(uid, exercise.id) }
                }
            }
        )
    }

    /**
     * The Free Lift side tag's tap: the next Free Lift set of the one-side move shown is for the other
     * side. Display and logging only: nothing goes to the motor.
     */
    fun toggleFreeLiftSide() {
        if (_uiStateFlow.value.authRequired) return
        _uiStateFlow.update { ui ->
            val side = ui.freeLiftSideShown ?: return@update ui
            val id = ui.activeExerciseId ?: return@update ui
            ui.copy(freeLiftSide = PerSide.otherSide(id, side).copy(userId = ui.activeUser?.id))
        }
    }

    fun stepRoutine(delta: Int) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        if (ui.routineSteps.isNotEmpty()) {
            val nextIdx = (ui.currentStepIdx + delta).coerceIn(0, ui.routineSteps.lastIndex)
            if (nextIdx == ui.currentStepIdx) return
            val step = ui.routineSteps[nextIdx]
            val ex = ui.exercises.firstOrNull { it.id == step.exerciseId }
            // Side 1 -> Side 2 of a set (e.g. Next after a switch held for the weight): Side 2 keeps the
            // load and attachment Side 1 was done with, as the advance after a log does: nothing is sent, and
            // what is still owed for Side 1 stays owed.
            val sideSwitch = PerSide.isSideSwitch(ui.currentStep, step)
            changeExerciseWhenWeightOff(
                // Still on the step the tap was made on: same routine run (by identity), step and exercise.
                stillCurrent = { now ->
                    now.routineSteps === ui.routineSteps &&
                        now.currentStepIdx == ui.currentStepIdx &&
                        now.activeExerciseId == ui.activeExerciseId
                },
                change = {
                    // "SWITCH SIDES" is the rest between one set's sides: not of a set moved on to
                    val withinSet = sideSwitch || PerSide.isSideSwitch(step, ui.currentStep)
                    it.copy(
                        currentStepIdx = nextIdx,
                        activeExerciseId = step.exerciseId,
                        restIsSideSwitch = it.restIsSideSwitch && withinSet
                    )
                },
                send = send@{
                    if (sideSwitch) {
                        // Only with the weight confirmed off: the lifter turns around or swaps hands.
                        if (sideSwitchHeldNow()) return@send MotorSend.NO_LINK
                        if (_uiStateFlow.value.authRequired) return@send MotorSend.REFUSED
                        changeAttachmentSend = null
                        changeWeightSeqAtStart = null
                        carryAutoWeightToSide2Locked(ui.routineSteps[ui.currentStepIdx], step)
                        return@send MotorSend.SENT
                    }
                    // The attachment the step uses (item pick, then default, then the exercise's own)
                    // for the lifter the UI shows as it is sent (a lifter switch writes its lifter
                    // there before it commits, under the same lock).
                    sendAttachmentAndWeight(ex?.let { _uiStateFlow.value.accessoryFor(it, step) }, loadFor = step.exerciseId) {
                        // A fixed step its typed weight; an AUTO step the lifter's Auto-Adjust weight (in memory)
                        setWeightTracked(
                            routineStepWeightLocked(_uiStateFlow.value.activeUser?.id, step), step.mode, step.modifierPct,
                            allowWhileEngaged = false, owedIfLinkLost = false
                        )
                    }
                },
                afterChange = {
                    resetReps()
                    ui.activeUser?.id?.let { uid ->
                        scope.launch { refreshOverload(uid, step.exerciseId) }
                    }
                }
            )
        } else if (ui.exercises.isNotEmpty()) {
            val curIdx = ui.exercises.indexOfFirst { it.id == ui.activeExercise?.id }.coerceAtLeast(0)
            val nextIdx = (curIdx + delta + ui.exercises.size) % ui.exercises.size
            selectFreeExercise(ui.exercises[nextIdx])
        }
    }

    /**
     * [send]s another step's or exercise's attachment and weight, then shows it ([change]) and runs
     * [afterChange]; never under load. With the weight off this happens right away. With it on, the
     * weight is turned off first, and this happens only once it reads off, while this is still the
     * latest change request and [stillCurrent] holds (so rapid taps never land out of order). If it
     * still reads on (or [send] is refused, or can't reach the motor), the screen doesn't change
     * and the lifter is told.
     */
    private fun changeExerciseWhenWeightOff(
        stillCurrent: (KioskUiState) -> Boolean = { true },
        change: (KioskUiState) -> KioskUiState,
        send: () -> MotorSend,
        onApplied: () -> Unit = {},
        afterChange: () -> Unit
    ) {
        val request = exerciseChangeSeq.incrementAndGet()
        var sendResult = MotorSend.SENT
        val sendAndNote = {
            sendResult = send()
            sendResult == MotorSend.SENT
        }
        if (applyExerciseChange(request, stillCurrent, sendAndNote, change, onApplied = onApplied)) {
            afterChange()
            return
        }
        scope.launch {
            disableWeightForChange()
            sendResult = MotorSend.SENT
            if (applyExerciseChange(request, stillCurrent, sendAndNote, change, onApplied = onApplied)) {
                afterChange()
            } else if (exerciseChangeSeq.get() == request && stillCurrent(_uiStateFlow.value) &&
                !_uiStateFlow.value.authRequired
            ) {
                // Not superseded, so the weight still reads on (or the send was refused, or reached
                // no motor). Not shown if the kiosk locked: that refuses the send too.
                val msg = changeRefusedMessage(sendResult)
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
            }
        }
    }

    /**
     * If the weight reads off, [request] is still the latest change request and [stillCurrent]
     * holds, [send]s the attachment and weight of the step or exercise and then, unless the send
     * was refused, applies [change] to the screen; returns whether it did. Checked, sent and applied
     * in one block under the Auto-Complete guard's lock: a countdown that ran out for the previous
     * step or exercise is not logged against the new one, and no frame the kiosk handles lands in
     * between. The local daemon's own copy of its last frame isn't under that lock, and the daemon
     * can engage on its own (a Smart Handle press), so [send] checks the weight again
     * (`allowWhileEngaged = false`) and returns false if it refused (or no link carried it while
     * there is a motor): the screen then keeps what it shows rather than show a step whose
     * attachment wasn't sent. An attachment that went out without being shown (the weight was
     * refused just after it, or the change no longer applied) is not left under load: the weight
     * is turned off ([sendAttachmentAndWeight], and below).
     *
     * [beforeApply] runs under the same lock once [send] succeeded, just before [change] is
     * published: a workout start makes its prepared session and lifter the engine's active ones
     * there (engine stateLock inside telemetryLock). It must not suspend or do I/O, and is only for
     * a caller whose [stillCurrent] is the default, so the change always applies once it has run.
     * It runs before the screen update so that a session mirror pass in between already reads the
     * new session and lifter, and can't write the old ones over the new routine.
     *
     * [onApplied] runs under the same lock once [change] is published (only if it applied): a
     * workout start ends the set shown there. Same rules as [beforeApply].
     */
    private fun applyExerciseChange(
        request: Long,
        stillCurrent: (KioskUiState) -> Boolean = { true },
        send: () -> Boolean,
        change: (KioskUiState) -> KioskUiState,
        beforeApply: () -> Unit = {},
        onApplied: () -> Unit = {}
    ): Boolean = synchronized(telemetryLock) {
        if (exerciseChangeSeq.get() != request || loadBlockedNow()) return@synchronized false
        val current = _uiStateFlow.value
        if (!stillCurrent(current)) return@synchronized false
        // The move it changes to, for a lowered-load notice said as its load goes out ([noticeBarMove]).
        if (!withNoticeBarMove({ change(_uiStateFlow.value).activeBarMove }, send)) {
            restoreChangeDeclaration()
            // Not shown: the hold follows the exercise still shown, not the one the send was for.
            syncOffTonalHoldLocked()
            return@synchronized false
        }
        beforeApply()
        // update() may run the lambda more than once; `applied` holds the run that was committed.
        var applied = false
        _uiStateFlow.update {
            applied = stillCurrent(it)
            if (applied) change(it) else it
        }
        // Button engages held while the exercise now shown is off-Tonal, released once it isn't.
        syncOffTonalHoldLocked()
        if (applied) {
            appliedExerciseChangeSeq = request
            lastAutoLoggedStepKey = null
            loggedAwaitingAdvance = null
            dropPendingAutoCompleteFire()
            noteChangeAttachment()
            onApplied()
        } else {
            // Sent, but no longer the change to show (the screen moved on meanwhile).
            disableWeight()
            restoreChangeDeclaration()
        }
        applied
    }

    /** Unit tests only: how many sets [logCompletedSetInternal] has counted as committed. */
    internal fun committedSetCountForTest(): Long = committedSetSeq.get()

    /** Unit tests only: run once a workout start has applied, after its rep reset (the start's last step). */
    @Volatile
    internal var afterWorkoutStartedForTest: (() -> Unit)? = null

    /** Unit tests only: runs in a kiosk log ([logCompletedSetInternal]) just before its set is saved. */
    @Volatile
    internal var beforeSetSaveForTest: (suspend () -> Unit)? = null

    /**
     * Unit tests only: runs in [logCompletedSetInternal] when another log holds the lock and it
     * calls its `onBusy` (after that call), outside every lock.
     */
    @Volatile
    internal var onLogSetBusyForTest: (() -> Unit)? = null

    /**
     * Unit tests only: runs once a release's auto-log retry (the one its `onBusy` launches) has
     * finished, outside every lock.
     */
    @Volatile
    internal var afterLogSetBusyRetryForTest: (() -> Unit)? = null

    /** Unit tests only: run on the logging thread once a set is saved and broadcast, before the routine advances. */
    @Volatile
    internal var beforeLogSetAdvanceForTest: (() -> Unit)? = null

    /**
     * Unit tests only: run on the logging thread once a set is saved, as the records of the lifter who lifts next
     * (the Work-In partner after a rotation) are read, before the routine advances (a throw fails the read, as a
     * database error does).
     */
    @Volatile
    internal var beforeLoggedSetPrsReadForTest: (() -> Unit)? = null

    /** Unit tests only: runs in a Free Lift log's Work-In follow-up just before the partner's weight is sent. */
    @Volatile
    internal var beforeFreeLiftPartnerSendForTest: (() -> Unit)? = null

    /** Unit tests only: run on the logging thread as a log that saved a set is about to finish. */
    @Volatile
    internal var beforeLogSetFinishForTest: (() -> Unit)? = null

    /** The "Complete & Log Set" button. */
    fun logCompletedSet(repsOverride: Int? = null) {
        if (_uiStateFlow.value.authRequired) return
        // The set the lifter tapped on. A tap made just as another log (e.g. the Auto-Complete timer)
        // logs this set must not log the next step as a second set: skipped if this set was logged
        // (or asked about) by the time it runs. One made once a set shows as logged is for the next
        // set: it waits for that log to finish instead of being dropped. Skipped quietly if the kiosk
        // locked while it waited, but not while the lock is only being checked (authChecking): the
        // kiosk is in use then (at startup, after a sync settings change), and that check can take
        // seconds, so the tap would be lost.
        val tap = tapSet()
        scope.launch {
            logCompletedSetInternal(
                repsOverride,
                guard = { ui, _ -> !ui.authRequired && isTapStillOpen(tap) },
                waitIfBusy = true,
                tellIfAwaitingAdvance = true
            )
        }
    }

    /**
     * The set an open "No reps counted" prompt asks about: its key ([setKeyOf], for the tap guard)
     * and its claim (generation and workout). Cleared when that set ends. [promptId] binds the
     * dialog to it ([KioskEffect.ConfirmReps]): a dialog left on screen after a newer prompt opened
     * (the close of its own came too late) must not log its count into the newer prompt's set nor
     * close that prompt. Random, so a dialog restored after the process restarted matches no prompt.
     * [lift] is the lift that was in hand when it opened (its weight, mode, modifier, attachment and
     * routine rep goal, recorded then, before anything loads on the motor after the release),
     * remembered with the entered count; null when the weight was off at the tap with no lift in hand.
     */
    private data class RepConfirmTarget(
        val setKey: String,
        val claim: SetClaim,
        val lift: RememberedLift? = null,
        val promptId: String = java.util.UUID.randomUUID().toString(),
        /** A "Done off the Tonal" prompt's prefilled weight (logged if none is entered); null for any other prompt, or one with nothing prefilled. */
        val offTonalWeightLb: Double? = null,
        /** A "Done off the Tonal" prompt: its set is logged only at a weight (the one entered, else [offTonalWeightLb]). */
        val offTonal: Boolean = false
    )

    /** The set that the open "No reps counted" prompt asks about; cleared when that set ends. */
    @Volatile
    private var repConfirmTarget: RepConfirmTarget? = null

    /**
     * The prompt that may be on screen, or whose confirmed count is on its way to be logged: set
     * with [repConfirmTarget] when it opens ([KioskEffect.ConfirmReps]). Unlike [repConfirmTarget],
     * a confirmation doesn't consume it: it stays set until the kiosk closes the prompt
     * ([dismissRepPromptLocked]), so a frame reading the weight on still drops the confirmed count,
     * or until that count's log passes its last check (or gives up). A Cancel in the dialog leaves
     * it set: the next close then finds no dialog, which is harmless. Written under
     * [telemetryLock]; read lock-free by [repPromptMayStayOpen].
     */
    @Volatile
    private var shownRepPrompt: RepConfirmTarget? = null

    /**
     * Close an open "No reps counted" prompt ([KioskEffect.DismissRepPrompt]): a frame read the
     * weight on or an engage request arrived (it covers WEIGHT OFF), or the set it asks about ended
     * ([resetSetReps]). Its count, also one already confirmed, is no longer logged. Called under
     * [telemetryLock], where the prompt opens too, so a frame can't land between the prompt's last
     * weight check and its opening. Never suspends.
     */
    private fun dismissRepPromptLocked() {
        val closed = shownRepPrompt ?: repConfirmTarget ?: return
        repConfirmTarget = null
        shownRepPrompt = null
        _effectsFlow.tryEmit(KioskEffect.DismissRepPrompt(closed.promptId))
    }

    /**
     * Whether an open "No reps counted" dialog may stay on screen (it covers WEIGHT OFF). The dialog
     * checks this itself when it starts and while it is started
     * ([com.swonal.kiosk.ui.dialogs.guardRepPrompt]), so a [KioskEffect.DismissRepPrompt] emitted
     * while nothing collected effects (the Activity stopped) can't leave it restored over WEIGHT
     * OFF. False once the kiosk has closed the prompt ([shownRepPrompt]), while the weight reads on
     * ([isWeightCurrentlyEngaged]) or its "off" can't speak for the motor ([weightOffUnvouched], or
     * no live telemetry at all: [isWeightConfirmedOff]),
     * while a motor is expected and its frames went stale ([motorFramesStale]), or while an engage
     * request (a Weight On tap, a remote enable, a Smart Handle press) no frame has resolved yet may
     * be turning the weight on ([loadBlockedNow]). Lock-free and never suspends.
     */
    fun repPromptMayStayOpen(nowMs: Long = monotonicNowMs()): Boolean {
        val shown = shownRepPrompt ?: return false
        return repPromptMayStayOpen(shown.promptId, nowMs)
    }

    /**
     * As [repPromptMayStayOpen], for the dialog of prompt [promptId] ([KioskEffect.ConfirmReps]):
     * also false once a newer prompt replaced it, so a dialog whose close came too late closes itself.
     */
    fun repPromptMayStayOpen(promptId: String, nowMs: Long = monotonicNowMs()): Boolean =
        shownRepPrompt?.promptId == promptId && !isWeightCurrentlyEngaged() && !weightOffUnvouched() && isWeightConfirmedOff() &&
            (!motorFramesStale(nowMs) || localFrameFresh()) && !loadBlockedNow(nowMs)

    /**
     * For the "No reps counted" prompt: the local daemon's current connection (its first frame
     * reconciled) sent a frame within [MotorAccessoryGate.TELEMETRY_FRESH_MS], by the daemon
     * client's own stamp, so also before the repository's collector has handled it. The weight state
     * itself is read from that frame by [isWeightCurrentlyEngaged]; the client stamps a frame only
     * once it is published, so a fresh stamp never vouches for the frame before it. A stalled
     * stream's last frame is not fresh. Lock-free.
     */
    private fun localFrameFresh(): Boolean =
        localDaemon.hasReconciledCurrentConnection() &&
            localDaemon.isLastTelemetryFresh(MotorAccessoryGate.TELEMETRY_FRESH_MS)

    /** Unit tests only: runs in a confirmed "No reps counted" count's log once its session is ready, before its last check. */
    @Volatile
    internal var beforeConfirmedCountSaveForTest: (suspend () -> Unit)? = null

    /**
     * The dialog of prompt [promptId] closed itself ([repPromptMayStayOpen]): its count is no longer
     * logged. A newer prompt (another id) is left open: the old dialog's close is not about it.
     * Null (unit tests) closes whichever prompt is open.
     */
    fun closeRepPrompt(promptId: String? = null) {
        synchronized(telemetryLock) {
            val open = shownRepPrompt ?: repConfirmTarget ?: return
            if (promptId == null || open.promptId == promptId) dismissRepPromptLocked()
        }
    }

    /** What a tap was for: its set ([setKeyOf]), and [committedSetSeq] and [repConfirmTarget] at the tap. */
    private data class SetTap(val setKey: String, val committedSeq: Long, val prompt: RepConfirmTarget?)

    /** Read under [telemetryLock], so it is what the screen showed: the logged step or the next one. */
    private fun tapSet(setKey: String? = null): SetTap = synchronized(telemetryLock) {
        SetTap(setKey ?: setKeyOf(_uiStateFlow.value), committedSetSeq.get(), repConfirmTarget)
    }

    /**
     * Under [telemetryLock]: whether [tap]'s set was logged since ([committedSetSeq]): a set
     * committed since, unless that was the only one and another set (the lifter had moved on while
     * it saved). Every log counts its set before it releases [logSetMutex].
     */
    private fun setLoggedSince(tap: SetTap): Boolean {
        val since = committedSetSeq.get() - tap.committedSeq
        return since >= 2L || (since == 1L && lastCommittedSetKey == tap.setKey)
    }

    /**
     * Whether [tap]'s set is still neither logged nor asked about since the tap. Logged: a set
     * committed since, unless that was the only one and another set (the lifter had moved on while
     * it saved); Free Lift sets of one exercise share a key, so any one since counts. Asked about:
     * a "No reps counted" prompt opened for it since (a second tap while the first was asking).
     * Called under [telemetryLock].
     */
    private fun isTapStillOpen(tap: SetTap): Boolean {
        val notLogged = !setLoggedSince(tap)
        val prompt = repConfirmTarget
        val notAsked = prompt === tap.prompt || prompt?.setKey != tap.setKey
        return notLogged && notAsked
    }

    /**
     * "No reps counted" prompt: log the entered count, but only for the set that opened the prompt.
     * If the user, routine step or exercise changed while it was open (e.g. from the companion), the
     * set was logged elsewhere or its workout ended, nothing is logged and the kiosk says so. Only
     * for the dialog's own prompt [promptId] ([KioskEffect.ConfirmReps]): a dialog a newer prompt
     * replaced logs nothing (and leaves that prompt open); null (unit tests) takes the current one.
     */
    fun confirmRepCount(reps: Int, promptId: String? = null, weightLb: Double? = null) {
        if (_uiStateFlow.value.authRequired) return
        // Used up by this confirmation: a second tap, or the reset after this log, has nothing to close.
        val target = synchronized(telemetryLock) {
            repConfirmTarget?.takeIf { promptId == null || it.promptId == promptId }
                ?.also { repConfirmTarget = null }
        }
        if (target == null) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(PROMPT_SET_CHANGED))
            return
        }
        // A "Done off the Tonal" prompt: the weight entered, else the one it was prefilled with. With neither (its weight
        // box was blank) nothing is logged: the card's Log Set needs a weight, so only another caller gets here.
        val offTonalWeight = if (target.offTonal) weightLb ?: target.offTonalWeightLb else null
        if (target.offTonal && offTonalWeight == null) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(OFF_TONAL_WEIGHT_NEEDED))
            return
        }
        // As for the button: a set logged since this tap (e.g. by the Auto-Complete timer) is not
        // logged twice; the kiosk says so. Skipped quietly if the kiosk locked while it waited (not
        // while the lock is only being checked, as for the button). The claim drops it too if the
        // set ended meanwhile (logged elsewhere, reset, workout ended or replaced).
        val tap = tapSet(target.setKey)
        // Not once the prompt closed under it (a frame or an engage request read the weight on), nor
        // while its "off" no longer speaks for the motor: this count was entered for a set that may
        // have started again. Checked with the set-log lock held, and again just before the save.
        val stillValid = { shownRepPrompt === target && repPromptMayStayOpen() }
        scope.launch {
            try {
                logCompletedSetInternal(
                    reps,
                    guard = { ui, _ ->
                        !ui.authRequired && (stillValid() && isTapStillOpen(tap)).also { open ->
                            if (!open) _effectsFlow.tryEmit(KioskEffect.ShowMessage(PROMPT_SET_CHANGED))
                        }
                    },
                    // Under telemetryLock. Past it, the count is this log's: the reset that follows
                    // the save has no prompt left to close.
                    stillValidAtSave = { stillValid().also { if (it) shownRepPrompt = null } },
                    waitIfBusy = true,
                    tellIfAwaitingAdvance = true,
                    claim = target.claim,
                    prompted = target.lift,
                    offTonalWeightLb = offTonalWeight
                )
            } finally {
                // However the log ended, this confirmation's prompt is gone (the dialog closed on it).
                synchronized(telemetryLock) { if (shownRepPrompt === target) shownRepPrompt = null }
            }
        }
    }

    /**
     * @param guard checked right after this call owns [logSetMutex] (so no other log can run
     *   between the check and the log), with the UI state and telemetry the set will be logged
     *   from, both read in the same [telemetryLock] block it runs in; `false` skips the log.
     * @param waitIfBusy whether to wait (up to [LOG_SET_WAIT_MS]) for a log that is already
     *   running, then check [guard]; if that log is still running after it, the kiosk says so.
     * @param onBusy called instead when another log is already running and [waitIfBusy] is false.
     * @param tellIfAwaitingAdvance whether to say why nothing is logged when the step shown is
     *   already logged and waiting to advance ([loggedAwaitingAdvance]): the button does,
     *   automatic logs skip it quietly.
     * @param askIfNoneCounted with no [repsOverride] and nothing counted, whether to ask "No reps
     *   counted" (the button does); otherwise nothing is logged.
     * @param rearmIfNoneCounted the Auto-Complete timer's log: when nothing is logged for want of
     *   reps, re-arm the timer (its fire and this log's cancel held it off), unless a ✕ came after
     *   this log's cancel.
     * @param claim for a log queued for a particular set (the release auto-log, the rep prompt):
     *   checked here, after the queueing, so a set that ended meanwhile (logged elsewhere, reset,
     *   workout ended or replaced, user/step/exercise changed) logs nothing and shows
     *   [setChangedMessage] (null: nothing, for the Auto-Complete timer), unless [quietIfLoggedSince]
     *   is given and that set was logged since ([setLoggedSince]: another log of it ended the claim,
     *   so nothing is said).
     * @param stillValidAtSave checked again under [telemetryLock] just before the save (after a
     *   Free Lift session this call makes): `false` saves nothing, drops that session and says
     *   [PROMPT_SET_CHANGED].
     * @param prompted the confirmed "No reps counted" prompt's record of the lift that was in hand
     *   when it opened ([RepConfirmTarget.lift]): remembered with the entered count.
     * @param repsCount the count [repsOverride] was taken from, and the lift released with it, when
     *   that was read before this call (the release auto-log: at the release, so a lift released
     *   since doesn't lend it its load); null: the count read here with the held reps.
     * @param offTonalWeightLb a confirmed "Done off the Tonal" prompt's weight: the set is logged at it, in standard
     *   at 0%, and nothing from the motor (its lowest weight, a cable pull) counts for it. On an off-Tonal exercise
     *   without it, the lifter is always asked ([askIfNoneCounted]), or (an automatic log) nothing is logged.
     */
    private suspend fun logCompletedSetInternal(
        repsOverride: Int? = null,
        guard: ((KioskUiState, TelemetryFrame) -> Boolean)? = null,
        stillValidAtSave: (() -> Boolean)? = null,
        waitIfBusy: Boolean = false,
        onBusy: (() -> Unit)? = null,
        onUncommitted: (() -> Unit)? = null,
        tellIfAwaitingAdvance: Boolean = false,
        askIfNoneCounted: Boolean = true,
        rearmIfNoneCounted: Boolean = false,
        claim: SetClaim? = null,
        setChangedMessage: String? = PROMPT_SET_CHANGED,
        quietIfLoggedSince: SetTap? = null,
        prompted: RememberedLift? = null,
        repsCount: CountedLift? = null,
        offTonalWeightLb: Double? = null
    ) {
        // A claim that no longer matches: says so, unless the set was logged since (see the KDoc).
        fun tellSetChanged() {
            val message = setChangedMessage ?: return
            if (quietIfLoggedSince != null && synchronized(telemetryLock) { setLoggedSince(quietIfLoggedSince) }) return
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(message))
        }
        if (waitIfBusy) {
            // A flag, not the result: the timeout can still fire once the block has returned.
            var owned = false
            withTimeoutOrNull(LOG_SET_WAIT_MS) {
                logSetMutex.lock()
                owned = true
            }
            if (!owned) {
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(LOG_SET_BUSY))
                return
            }
        } else if (!logSetMutex.tryLock()) {
            if (onBusy != null) {
                onBusy()
                onLogSetBusyForTest?.invoke()
            }
            return
        }
        var committed = false
        // The saved set's award check, started once logSetMutex is released (finally, below).
        var awardSet: AwardCelebrations.SetToCheck? = null
        var counted = false
        var loggedSetKey = ""
        // Counts the saved set (see committedSetSeq) once. Called under telemetryLock, in the same
        // block that makes it show as logged.
        fun countCommitted() {
            if (!committed || counted) return
            counted = true
            countCommittedSet(loggedSetKey)
        }
        // A tap on an attachment while the set is logged (the reads below suspend) wins over a
        // free-lift partner rotation's attachment (same exercise); a routine's next step still applies.
        val gateGeneration = motorAccessoryGate.generation
        try {
            // One snapshot for both the guard and the log, taken in the same telemetryLock block the
            // guard runs in (the Auto-Complete guard takes it again; it is reentrant): frames, the
            // timer, step and exercise changes and safety events all change under that lock, so
            // nothing lands between what is checked and what is logged. The change requests made so
            // far are counted with it: a step, exercise or workout change asked for after this (it
            // may still be waiting for the weight to go off) is what the lifter wants instead of
            // this set's advance.
            var changeSeqAtLog = 0L
            // The last change that applied ([appliedExerciseChangeSeq]): one applied after this
            // (even back to the same exercise) sent its own weight, and a Work-In partner's never
            // goes out over it.
            var appliedAtLog = 0L
            var awaitingAdvanceMessage: String? = null
            var liftAtLog = LiftAtLog.NONE
            var cancelsAtLog = 0L
            val snapshot = synchronized(telemetryLock) {
                val ui = _uiStateFlow.value
                val telemetry = _telemetryFlow.value
                changeSeqAtLog = exerciseChangeSeq.get()
                appliedAtLog = appliedExerciseChangeSeq
                liftAtLog = liftAtLogLocked(telemetry, ui, ui.activeExercise?.let { attachmentOwedFor(it, ui) })
                if (guard == null || guard(ui, telemetry)) {
                    awaitingAdvanceMessage = loggedAwaitingAdvance?.takeIf { it.isShownIn(ui) }?.message
                    // However this set is being logged (button, timer, release, voice), its countdown
                    // is done. In this block, for the set the snapshot shows: a set that ends after it
                    // (and the frame that re-arms the timer for the next one) isn't held off by it.
                    cancelsAtLog = cancelAutoCompleteLocked()
                    ui to telemetry
                } else {
                    null
                }
            }
            val (ui, telemetry) = snapshot ?: return
            afterLogSnapshotForTest?.invoke()
            // This step's set is already logged; it is waiting for the weight to go off (or the
            // motor to be reachable) and Next. Held for the motor but a link is up again (and the
            // motor software answers on it): only Next (with the weight off) is left to do. Held for
            // the weight but the motor software stopped answering: turning it off can't be confirmed.
            val heldMessage = awaitingAdvanceMessage?.let {
                val unanswered = isMotorSoftwareUnreachable()
                val linkUp = (localDaemon.connected.value || canSendMotorViaServer()) && !motorBoardLinkLost() && !unanswered
                when {
                    it == SET_LOGGED_MOTOR_UNREACHABLE && linkUp -> SET_LOGGED_WEIGHT_ON
                    (it == SET_LOGGED_WEIGHT_ON || it == SET_LOGGED_TAP_NEXT) && unanswered -> SET_LOGGED_MOTOR_UNREACHABLE
                    else -> it
                }
            }
            if (heldMessage != null) {
                if (tellIfAwaitingAdvance) _effectsFlow.tryEmit(KioskEffect.ShowMessage(heldMessage))
                return
            }
            val user = ui.activeUser ?: return
            val exercise = ui.activeExercise ?: run {
                // Say why instead of silently doing nothing (never log against a substitute exercise).
                val msg = if (ui.missingExerciseId != null) MISSING_EXERCISE_NOT_LOGGED else NO_EXERCISE_NOT_LOGGED
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
                return
            }
            val step = ui.currentStep
            // The held set count, not telemetry.repCount: the V1 board zeroes that when the weight turns off.
            // Synced to this set first, so a user, step or exercise change since the last frame reads 0.
            // Read together with the lift released with that count and the load shown: if a later
            // engagement's rep has replaced the count since the snapshot, the set is logged at that
            // lift's load, not the snapshot's ([liftAtLog] is from before that count), and remembered as
            // that lift ([liftAtRead]).
            var countedAtRead = CountedLift(null)
            var frameAtRead = telemetry
            var liftAtRead = liftAtLog
            val current = synchronized(telemetryLock) {
                syncSetRepKey(ui).also {
                    countedAtRead = countedLiftLocked()
                    frameAtRead = _telemetryFlow.value
                    liftAtRead = liftAtLogLocked(frameAtRead, ui, liftAtLog.accessory)
                }
            }
            if (claim != null &&
                (current.claim.generation != claim.generation ||
                    !SetRepTracker.isSameWorkout(claim.sessionId, ui.sessionState.activeSessionId))
            ) {
                tellSetChanged()
                return
            }
            // Done off the Tonal: the motor's count (and its lowest weight) say nothing about the set, so the lifter is
            // asked for both reps and weight; an automatic log (the Auto-Complete timer, a release: [repsCount]) logs
            // nothing.
            val offTonal = OffTonal.isOffTonal(exercise)
            if (offTonal && offTonalWeightLb == null && (!askIfNoneCounted || repsCount != null)) return
            // No motor at all ([noMotorExpected]: none seen this run, none within its grace): the "Done off the Tonal"
            // card can't open, as it waits for live telemetry reading the weight off. A count the lifter entered with
            // the rep buttons (or one passed in, [repsOverride]) then logs as it did before the card, at the weight the
            // card would prefill, in standard.
            val hasCount = repsOverride in 1..SetRepsPolicy.MAX_REPS || current.reps > 0
            // The weight of the newest set the lifter logged of this move (read here, outside the lock): what they last
            // entered for it, if this run has no entry of theirs ([offTonalEntryLocked]).
            val lastLoggedLb = if (offTonal && offTonalWeightLb == null) {
                runCatchingCancellable { localEngine.lastSetWeightLb(user.id, exercise.id) }.getOrNull()
            } else {
                null
            }
            // With nothing known to prefill, the lowest weight a set can be logged at (never the motor's lowest weight).
            val noMotorWeightLb = if (offTonal && offTonalWeightLb == null && hasCount && noMotorExpected()) {
                synchronized(telemetryLock) { offTonalEntryLocked(user.id, exercise, step, lastLoggedLb).suggestedWeightLb } ?: Units.MIN_WEIGHT_LB
            } else {
                null
            }
            // The weight an off-Tonal set is logged at: the one entered, or with no motor the prefill; null otherwise.
            val offTonalLogWeightLb = offTonalWeightLb ?: noMotorWeightLb
            val offTonalAsk = offTonal && offTonalLogWeightLb == null
            val decision = if (offTonalAsk) {
                // The count the lifter set by hand, if any, replaces this as the prompt opens (it can still change).
                SetRepsPolicy.Decision.Confirm(SetRepsPolicy.suggestedReps(step?.targetReps))
            } else {
                SetRepsPolicy.decide(repsOverride, current.reps, step?.targetReps)
            }
            val reps = when (decision) {
                is SetRepsPolicy.Decision.Log -> decision.reps
                is SetRepsPolicy.Decision.Confirm -> {
                    // An automatic log (the Auto-Complete timer) with nothing held logs nothing, quietly.
                    if (!askIfNoneCounted) {
                        if (rearmIfNoneCounted) {
                            synchronized(telemetryLock) { autoCompleteTimer.rearmUnlessCancelledSince(cancelsAtLog) }
                        }
                        return
                    }
                    // Nothing counted and no explicit count: never log a guessed rep count; ask instead.
                    // The prompt is modal and covers WEIGHT OFF, and the weight can still be on here
                    // (no rep counted yet, or a set already logged with the weight on), so release it
                    // first and wait for that, and for a Weight On tap or handle press that may still
                    // be landing (bounded: see disableWeightForChange). If the release fails, keep
                    // WEIGHT OFF reachable: no prompt. A disable request the daemon accepted is not
                    // enough: live telemetry must show the weight off.
                    disableWeightForChange()
                    beforeRepPromptForTest?.invoke()
                    // Checked and opened under telemetryLock, where frames land: one reading the
                    // weight on after this closes the prompt again (dismissRepPromptLocked).
                    val refusal = synchronized(telemetryLock) {
                        when {
                            isWeightCurrentlyEngaged() -> RELEASE_FAILED
                            // An engage request no frame has resolved yet ([loadBlockedNow]: only
                            // while a motor is expected), or an "off" that can't speak for the
                            // motor: the daemon reports its board link down, or it is only the
                            // server's cached frame with no local link.
                            loadBlockedNow() || weightOffUnvouched() -> WEIGHT_STATE_UNKNOWN_NO_PROMPT
                            // Reads off, but no live telemetry says so (none yet, or the server's
                            // went quiet). WEIGHT OFF is a toggle and would try to engage here, so
                            // don't point at it.
                            !isWeightConfirmedOff() -> NO_TELEMETRY
                            // A motor may be there: only a fresh frame reading the weight off
                            // speaks for it (the last frame of a stalled stream, or none yet this
                            // run, whose "off" is only the startup default, can't: another client
                            // may have engaged it since).
                            motorLinkExpected() && !weightOffConfirmed(monotonicNowMs()) && !localFrameFresh() ->
                                WEIGHT_STATE_UNKNOWN_NO_PROMPT
                            // The set ended or changed while the release was awaited (a step or
                            // exercise change that waited for the weight to go off, a phone's log,
                            // a workout started or finished): a prompt for it would only be refused.
                            setEndedSince(current.claim) -> SET_CHANGED_BEFORE_PROMPT
                            else -> {
                                // Claimed before the release: if the set ends meanwhile, the
                                // entered count is not logged. With it, the lift this prompt asks
                                // about, recorded as it opens (from the log's snapshot).
                                val offTonalEntry = if (offTonalAsk) offTonalEntryLocked(user.id, exercise, step, lastLoggedLb) else null
                                val target = RepConfirmTarget(
                                    setKeyOf(ui), current.claim,
                                    // Off the Tonal no lift on the cables is the set's: none is recorded.
                                    lift = if (offTonalAsk) null else promptLift(user.id, exercise, step, telemetry, liftAtLog, setKeyOf(ui), current.claim),
                                    offTonalWeightLb = offTonalEntry?.suggestedWeightLb,
                                    offTonal = offTonalAsk
                                )
                                repConfirmTarget = target
                                shownRepPrompt = target
                                // Off the Tonal, prefilled with the count set with the rep buttons as it reads now (a tap
                                // while the release was awaited counts), never one only the cables made.
                                val setByHand = if (!offTonalAsk) null else repsOverride ?: setRepTracker.setReps.takeIf { setRepTracker.adjustment != 0 }
                                val suggestedReps = setByHand?.takeIf { it in 1..SetRepsPolicy.MAX_REPS } ?: decision.suggestedReps
                                _effectsFlow.tryEmit(KioskEffect.ConfirmReps(suggestedReps, target.promptId, offTonalEntry))
                                null
                            }
                        }
                    }
                    if (refusal != null) _effectsFlow.tryEmit(KioskEffect.ShowMessage(refusal))
                    return
                }
            }
            // Only full-weight reps are saved as reps_completed; the lighter ones apart (a +1 is full), never more
            // than the held count showed (a release's [SetClaim.held]: a later engagement's first rep clears the tracker's)
            val held = claim?.held ?: AssistedRepTracker.split(current.reps, current.lighterReps, current.lighterVolumeLb)
            // Done off the Tonal: the reps entered are the lifter's own, so none the cables counted lighter are taken from them.
            val split = if (offTonalLogWeightLb != null) AssistedRepTracker.split(reps, 0, 0.0)
                else AssistedRepTracker.split(reps, held.assistedReps ?: 0, held.assistedVolumeLb ?: 0.0)
            // Where this set was logged; the routine advances from here, not from wherever the UI is now.
            val loggedSteps = ui.routineSteps
            val loggedIdx = ui.currentStepIdx
            val loggedExerciseId = ui.activeExerciseId

            var sessionId = ui.sessionState.activeSessionId
            var createdSessionId: String? = null
            if (sessionId == null) {
                val prepared = try {
                    localEngine.prepareSession(user.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return
                }
                val id = prepared.session.id
                val activated = synchronized(telemetryLock) {
                    val state = localEngine.getSessionState()
                    // A deleted profile cannot switch lifters on activation. Keep the session
                    // and let logSet report the missing user, as for an existing session.
                    if (state.activeSessionId != null ||
                        (prepared.user != null && state.activeUserId.isNotBlank() && state.activeUserId != user.id)
                    ) return@synchronized false
                    activateSessionLocked(prepared)
                    _uiStateFlow.update { it.copy(sessionState = it.sessionState.copy(activeSessionId = id)) }
                    true
                }
                if (!activated) {
                    localEngine.discardPreparedSession(id)
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("The workout changed. Nothing was logged."))
                    return
                }
                sessionId = id
                createdSessionId = id
                saveAfterPublish("First set session not fully saved") { localEngine.persistActiveUser(prepared) }
            }
            if (stillValidAtSave != null) {
                beforeConfirmedCountSaveForTest?.invoke()
                if (!synchronized(telemetryLock) { stillValidAtSave() }) {
                    // Nothing is saved: the session this log made for it is dropped again.
                    createdSessionId?.let { id ->
                        localEngine.clearActiveSessionIf(id)
                        _uiStateFlow.update {
                            if (it.sessionState.activeSessionId != id) it
                            else it.copy(sessionState = it.sessionState.copy(activeSessionId = null))
                        }
                        runCatching { localEngine.discardUnusedSession(id) }
                    }
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(PROMPT_SET_CHANGED))
                    return
                }
            }

            // Null in Free Lift: the engine uses the lifter's Default Rest (or none while their timer is Off).
            val restSec = step?.restSeconds
            val setNumber = step?.setNumber ?: 1
            // The set this log ends: its reps (and the board's counter) are reset only while it is
            // still the current one. A lifter picked while it saves (a tap or a Companion switch)
            // starts their own set, and their reps stay.
            val genAtLog = current.claim.generation
            // Ends the logged set's count (under telemetryLock). A routine step's reps from here until
            // it advances (or is held as logged) get no countdown cues (repCueTarget): its set is logged.
            val loggedStepForCues = loggedSteps.takeIf { it.isNotEmpty() }
                ?.let { LoggedStep(it, loggedIdx, loggedExerciseId, setOf(user.id), message = "") }
            fun endLoggedSetCountLocked() {
                resetSetRepsLocked()
                loggedSteps.getOrNull(loggedIdx)?.let { dropHeldLoadOfLoggedSetLocked(user.id, it) }
                loggedStepForCues?.let { repCuesLoggedSet = setRepTracker.generation to it }
            }
            val endLoggedSet = {
                synchronized(telemetryLock) {
                    if (setRepTracker.generation == genAtLog) {
                        endLoggedSetCountLocked()
                        resetBoardReps()
                    }
                }
            }

            // Once more right before the write (after any Free Lift session creation): narrows the
            // window in which the set can end elsewhere. Closing it fully needs the server to
            // reject a duplicate set.
            if (claim != null && !isClaimCurrent(claim, sessionId)) {
                tellSetChanged()
                return
            }
            // Whether the set being logged is still the one shown, for a Work-In partner's weight
            // (the engine's send inside logSet, and the Free Lift follow-up below), checked under
            // telemetryLock with the send: an exercise or step change applies under that lock and
            // sends its own weight, so the partner's never goes out over it. Free Lift: still Free
            // Lift on the logged exercise, the logged session still the engine's active one (not the
            // UI copy: a server session_state can write the server's own over it), the load shown at
            // the log (the dial, not the lift logged), and no change applied since (a pick of another
            // exercise and back sent that one's weight). A routine: the logged step of the same run, with no change asked for or
            // applied since. The lifter is checked by the send itself ([sendLifterWeight]).
            val loggedSessionId = sessionId
            val pairAtLog = localEngine.workInRevision()
            val loggedSetShown: () -> Boolean = {
                val nowUi = _uiStateFlow.value
                val noChangeSince = appliedExerciseChangeSeq == appliedAtLog
                if (loggedSteps.isEmpty()) {
                    val nowFrame = _telemetryFlow.value
                    noChangeSince &&
                        nowUi.routineSteps.isEmpty() &&
                        nowUi.activeExercise?.id == exercise.id &&
                        localEngine.getSessionState().activeSessionId == loggedSessionId &&
                        nowFrame.targetWeightLb == telemetry.targetWeightLb &&
                        nowFrame.profileMode == telemetry.profileMode &&
                        nowFrame.modifierPct == telemetry.modifierPct
                } else {
                    noChangeSince &&
                        exerciseChangeSeq.get() == changeSeqAtLog &&
                        nowUi.routineSteps === loggedSteps &&
                        nowUi.currentStepIdx == loggedIdx &&
                        nowUi.activeExerciseId == loggedExerciseId
                }
            }
            // Logged (and remembered) at the load the set was lifted at, even if the target changed since:
            // a confirmed "No reps counted" count's, the lift its prompt recorded; one logged after the
            // release (or during a re-grip that has counted nothing), the lift as released; the release
            // auto-log, the lift released with its reps, also if a newer lift is in hand by the time it
            // runs. Otherwise (logged mid-lift, or no lift of its own) the snapshot's load. A count that a
            // later engagement started after the snapshot is logged at that lift: as released with it if
            // it was released before the count was read, else the load shown then (in hand). A Work-In
            // partner's load for this set goes out in the same mode and %.
            val countSinceSnapshot = repsCount == null && current.countId != liftAtLog.countId
            // Off the Tonal: no lift on the cables is this set's (the motor only ever had its lowest weight).
            val lifted = if (offTonalLogWeightLb != null) null else prompted
                ?: synchronized(telemetryLock) {
                    val counted = repsCount ?: if (countSinceSnapshot) countedAtRead else liftAtLog.countedLift(current.countId)
                    releasedLiftForLogLocked(counted, user.id, exercise.id)
                }
            val loadShown = if (countSinceSnapshot) frameAtRead else telemetry
            // Done off the Tonal: the weight the lifter entered, in standard at 0%.
            val loggedWeightLb = offTonalLogWeightLb ?: lifted?.weightLb ?: loadShown.targetWeightLb
            val loggedMode = if (offTonalLogWeightLb != null) STANDARD_PROFILE else lifted?.mode ?: loadShown.profileMode
            val loggedModifierPct = if (offTonalLogWeightLb != null) 0 else lifted?.modifierPct ?: loadShown.modifierPct
            // A routine's next step, for a Work-In partner's weight: the exercise, mode and % they lift
            // next, and its weight for them (a fixed step's typed weight, an AUTO step's for that lifter).
            // Whose AUTO weight for it that lookup held at the lowest, not read yet: held again once the step shows.
            var partnerNextStepHeldFor: String? = null
            val partnerNextStep = loggedSteps.getOrNull(loggedIdx + 1)?.let { next ->
                PartnerNextStep(next.exerciseId, next.mode, next.modifierPct, program = next.programLoadPct != null) { partnerId ->
                    routineStepWeightFor(partnerId, next) { partnerNextStepHeldFor = partnerId }
                }
            }
            beforeSetSaveForTest?.invoke()
            loggedSetKey = setKeyOf(ui)
            var savedOutcome: SwonalDatabase.DbLoggedSetOutcome? = null
            fun publishSavedSet(setLog: SetLog, newPr: Boolean, totalVolume: Double) {
                noteSessionSet(setLog)
                emitLocalBroadcast("set_logged") {
                    put("setLog", SwonalJson.encodeToJsonElement(SetLog.serializer(), setLog.copy(userId = user.id)))
                    put("newPr", newPr)
                    put("totalVolume", totalVolume)
                }
            }
            val resp = runCatching {
                localEngine.logSet(
                    sessionId = sessionId,
                    userId = user.id,
                    exerciseId = exercise.id,
                    setNumber = setNumber,
                    mode = loggedMode,
                    modifierPct = loggedModifierPct,
                    weightLb = loggedWeightLb,
                    repsCompleted = split.fullReps,
                    restSeconds = restSec,
                    resetReps = endLoggedSet,
                    partnerWeightStillValid = loggedSetShown,
                    // Free Lift only: a Work-In partner's remembered Free Lift weight on this exercise
                    rememberedPartnerWeightLb = if (loggedSteps.isEmpty()) {
                        { partnerId, exerciseId -> rememberedFreeLiftWeightLb(partnerId, exerciseId) }
                    } else {
                        null
                    },
                    partnerNextStep = partnerNextStep,
                    // What the routine planned for this set (none in a free lift, apart from the side a
                    // one-side move's Free Lift tag shows).
                    plan = SetPlan.forLog(step, ui.currentStepIdx, exercise.id, ui.freeLiftSideShown),
                    assistedReps = split.assistedReps,
                    assistedVolumeLb = split.assistedVolumeLb,
                    onCommitted = { outcome ->
                        savedOutcome = outcome
                        committed = true
                    }
                )
            }.getOrElse { err ->
                if (committed) {
                    // The set exists even if rotation, rep reset or notification failed. Hold the
                    // same routine step as logged so neither a timer nor a manual retry duplicates it.
                    synchronized(telemetryLock) {
                        if (setRepTracker.generation == genAtLog) endLoggedSetCountLocked()
                        if (loggedSteps.isNotEmpty()) {
                            holdStepAsLogged(loggedSteps, loggedIdx, loggedExerciseId, user.id,
                                changeSeqAtLog, SET_LOGGED_TAP_NEXT)
                        }
                        countCommitted()
                    }
                    savedOutcome?.let { publishSavedSet(it.setLog, it.newPr, it.totalVolume) }
                    notifyDirtySync()
                }
                _setsLoggedFlow.update { it + 1 }
                if (err is CancellationException) throw err
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(if (committed) "Set saved. Follow-up failed." else err.message ?: "Failed to log set"))
                return
            }
            _setsLoggedFlow.update { it + 1 }
            // The rest that just started is the short "Switch sides" pause after a Side 1 step. In Free
            // Lift the side tag moves to the other side for the next set of this move (the lifter can
            // tap it back); kept on that exercise, so picking another one starts it at Side 1.
            val loggedSide = resp.setLog.side
            _uiStateFlow.update {
                it.copy(
                    // Not when the lifter has moved on to another set while this one saved.
                    restIsSideSwitch = step?.side == 1 && it.routineSteps === ui.routineSteps &&
                        (it.currentStepIdx == ui.currentStepIdx || PerSide.isSideSwitch(step, it.currentStep)),
                    // Not over a newer tag: another move picked, and its side tapped, while this set saved.
                    freeLiftSide = if (loggedSteps.isEmpty() && loggedSide != null && it.freeLiftSide == ui.freeLiftSide) PerSide.otherSide(exercise.id, loggedSide).copy(userId = resp.setLog.userId) else it.freeLiftSide
                )
            }
            var notedLift: RememberedLift? = null
            synchronized(telemetryLock) {
                // The lift this log recorded, and no other: a released lift it didn't log (another
                // set's) is not remembered with this set's reps
                // A count started after the snapshot: that lift, as read with the count
                val liftLogged = if (countSinceSnapshot) liftAtRead else liftAtLog
                notedLift = if (offTonalLogWeightLb != null) {
                    // Nothing from the motor is remembered for a set done off the Tonal; the weight entered prefills
                    // the next one (a prefill logged with no motor is not an entry).
                    if (offTonalWeightLb != null) offTonalLastWeightLb[offTonalKey(user.id, exercise.id)] = offTonalWeightLb
                    null
                } else {
                    rememberLoggedLocked(
                        user.id, exercise, step, loadShown, liftAtLog.accessory, reps, liftLogged.withoutReleased(), lifted, genAtLog,
                        split.fullReps
                    )
                }
                // A Work-In rotation loads the partner: the launch restore never moves the screen after it.
                if (resp.partnerRotation != null) markLaunchRestoreTakenOver()
                noteFirstSetLoggedLocked(user.id, exercise.id, step)
            }
            // Not between the two sides of a set: Side 2 keeps Side 1's weight, so an Auto-Adjust change
            // is told (and loaded) after Side 2.
            if (!PerSide.isSideSwitch(step, loggedSteps.getOrNull(loggedIdx + 1))) {
                announceWeightChange(notedLift, loggedSteps.getOrNull(loggedIdx + 1), resp.partnerRotation == null, exercise.name)
            }
            // Free Lift stays on this exercise, so a tap from now on is for its next set. A routine
            // step counts once the routine has advanced from it (or holds it as logged), below.
            if (loggedSteps.isEmpty()) synchronized(telemetryLock) { countCommitted() }
            // Logged (counted, entered or auto-logged): the next set starts at 0. The engine has
            // ended it already (endLoggedSet) unless a newer set began while it saved; this only
            // covers a log that didn't reach it.
            synchronized(telemetryLock) { if (setRepTracker.generation == genAtLog) endLoggedSetCountLocked() }

            // Publish the lifter of the set (rather than the session owner) in both paths.
            publishSavedSet(resp.setLog, resp.newPr, resp.totalVolume)
            resp.partnerRotation?.takeIf { localEngine.workInRevision() == pairAtLog }?.let { prRot ->
                emitLocalBroadcast("partner_rotated") {
                    put("userId", prRot.rotatedToUserId)
                    put("targetWeightLb", prRot.targetWeightLb)
                    put("exerciseId", exercise.id)
                }
            }
            notifyDirtySync()

            if (resp.newPr) {
                playEndOfSetCue(SwonalSoundEngine.Cue.PERSONAL_RECORD, 1800)
                _uiStateFlow.update { it.copy(lastPrBanner = exercise.name) }
                prBannerJob?.cancel()
                prBannerJob = scope.launch {
                    delay(5000L)
                    _uiStateFlow.update { it.copy(lastPrBanner = null) }
                }
            } else {
                playEndOfSetCue(SwonalSoundEngine.Cue.SET_COMPLETE, 1200)
            }
            // PR 13: celebration overlay / "First time!" note (sound and music dip stay above).
            // From the saved set: the engine clamps the weight and caps reps, and the PR log judged those.
            // Keyed by the set, so its award line can join this card ([AwardCelebrations]).
            val prEvent = awardCelebrations.emitForSet(
                celebrationFor(ui, user, exercise.id, exercise.name, exercise.accessory, resp.setLog.weightLb, resp.setLog.repsCompleted, resp),
                resp.setLog.id
            )
            awardSet = AwardCelebrations.SetToCheck.of(ui, user, resp.setLog.sessionId, resp.setLog.id, prEvent)

            val effectiveUid = resp.partnerRotation?.rotatedToUserId ?: user.id
            runCatching {
                beforeLoggedSetPrsReadForTest?.invoke()
                localEngine.getPrs(effectiveUid)
            }.onSuccess { prs -> publishPrs(effectiveUid, prs) }
            runCatching { localEngine.listSessions(effectiveUid) }.onSuccess { sessions ->
                if (_uiStateFlow.value.activeUser?.id == effectiveUid) {
                    _uiStateFlow.update { it.copy(recentSessions = sessions) }
                }
            }

            // A Partner Work-In rotation sets the partner's weight inside logSet, but that is
            // skipped while the weight is engaged (never change weight under load). Still owed?
            // Compared with what setWeight sends for it: within the daemon's weight range, which the
            // engine's rotation target (5-200 lb) can be outside. In the mode and % the set was logged
            // at, as the engine's send (the lift's, even if the target changed since), and owed unless
            // the load shown is all of it: weight, mode and % (a dial moved to another mode after the
            // release can show the same weight). Sent as the engine's send is ([deliverableCommand]: in
            // standard if experimental modes were turned off since).
            val rotation = resp.partnerRotation
            val rotationLoad = rotation?.let { deliverableCommand(weightCommandFor(it.targetWeightLb, loggedMode, loggedModifierPct)) }
            val rotationWeightOwed = rotationLoad != null && !rotationLoad.isShownBy(_telemetryFlow.value)
            // The partner's load for the routine's next step, when it differs from the logged set (another
            // exercise, mode or %: the engine worked it out for that step). Sent only with the advance to
            // that step, in its mode and %, so a step held as logged keeps the partner's load for the
            // logged exercise. A newer weight intent than the engine's send: one of those the daemon
            // refused is owed no longer once it goes out (a refusal from then on owes this one), and if
            // the advance shows the step without it, settleChangeWeight drops it too.
            val partnerNextStepLoad = rotation?.nextStepTargetLb?.let { lb ->
                loggedSteps.getOrNull(loggedIdx + 1)?.let { loadingFor(it.exerciseId) { weightCommandFor(lb, it.mode, it.modifierPct) } }
            }
            // Owed unless the motor itself has it ([motorHasLoad]): not the copy shown alone, which shows
            // the engine's send even if the daemon then refused it, and may match this load (same weight,
            // mode and % for another exercise). Skipping the send on it would drop that refused one
            // (settleChangeWeight) with the motor still on the previous lifter's load.
            fun partnerNextStepOwed(): Boolean =
                partnerNextStepLoad != null && synchronized(weightSendLock) { !motorHasLoad(partnerNextStepLoad) }
            // The owed weight is only for the lifter it was rotated to; someone may have picked
            // another lifter since. Read the engine's session state, not the UI copy: logSet's
            // rotation and the lifter picker (switchUser) both update it synchronously, while the
            // UI copy follows through a collector and can still show the previous lifter right
            // after the rotation, which would skip the owed weight for no reason.
            val loggedPairIsCurrent = {
                if (pairAtLog == null) rotation == null else localEngine.workInRevision() == pairAtLog
            }
            val onRotatedLifter = {
                loggedPairIsCurrent() && (rotation == null || localEngine.getSessionState().activeUserId == rotation.rotatedToUserId)
            }

            // Advance routine step if active. The advance is from the step this set was logged
            // against (captured above, before the reads that suspend).
            // The lifter may have stepped (Next/Prev), finished or switched while this set was
            // saving or during the disengage wait. The set stays logged; just don't advance.
            // Same routine run by identity: only starting a routine replaces the list, so this also
            // catches a restart of the same routine. Not the UI's session id: a server
            // session_state broadcast can overwrite it with the server's own value at any time.
            val showsLoggedStep = { now: KioskUiState ->
                now.routineSteps === loggedSteps &&
                    now.currentStepIdx == loggedIdx &&
                    now.activeExerciseId == loggedExerciseId
            }
            // Nor if they asked for another step, exercise or workout that is still waiting for the
            // weight to go off (the screen only changes once it is).
            val stillOnLoggedStep = { now: KioskUiState ->
                showsLoggedStep(now) && exerciseChangeSeq.get() == changeSeqAtLog &&
                    loggedPairIsCurrent()
            }
            // Not advancing while the logged step is still shown: don't log it again meanwhile.
            // Unless a change has applied since the log: then the lifter came back to this step
            // themselves (e.g. Next, then Prev, with the weight off), and it is theirs to log again.
            fun holdLoggedStep(message: String = SET_LOGGED_WEIGHT_ON) {
                synchronized(telemetryLock) {
                    holdStepAsLogged(loggedSteps, loggedIdx, loggedExerciseId, user.id, changeSeqAtLog, message)
                    // A tap from now on is told the step is held, or is for the step shown now.
                    countCommitted()
                }
            }
            beforeLogSetAdvanceForTest?.invoke()
            val updatedUi = _uiStateFlow.value
            if (loggedSteps.isEmpty()) {
                // Free Lift: same exercise. A Work-In rotation can change the attachment through the
                // next partner's default only, so a hand-picked one is kept; skip it if the lifter
                // has moved on to another exercise meanwhile (selecting it already applied that
                // one's attachment). The engine's own state says who lifts now (the UI's
                // sessionState can lag a frame), so a switch back to the previous lifter meanwhile
                // makes this result stale. The accessory gate holds it until the weight is confirmed
                // off; it is declared like any attachment the kiosk owes for what it shows.
                // Read, resolved and applied in one block under telemetryLock, so a step or exercise
                // change can't land in between and have this put the old one's attachment under it.
                if (rotation != null) synchronized(telemetryLock) {
                    val nowUi = _uiStateFlow.value
                    val ex = nowUi.activeExercise
                    val stillTheirTurn = localEngine.getSessionState().activeUserId == effectiveUid
                    if (nowUi.routineSteps.isEmpty() && ex != null && ex.id == exercise.id && stillTheirTurn && onRotatedLifter()) {
                        nowUi.rotationAccessoryChange(ex, user.id, effectiveUid)?.let { change ->
                            if (motorAccessoryGate.applyIfUnchangedSince(change, gateGeneration)) noteGateAttachment(change)
                        }
                    }
                }
                // The partner's weight can still be owed. Only while the kiosk is still on the set
                // that was just logged: same exercise and session, still Free Lift, the lifter it
                // was rotated to, and the load shown at the log. The user may have picked another
                // exercise, a routine, a lifter, a weight or a mode at any point since (while the set
                // was saving, or during the disengage wait); never put this exercise's partner
                // weight on their new choice ([loggedSetShown], as for the engine's own send).
                val stillOnLoggedSet = { onRotatedLifter() && loggedSetShown() }
                if (rotation != null && rotationLoad != null && rotationWeightOwed && stillOnLoggedSet()) {
                    if (isWeightCurrentlyEngaged()) {
                        disableWeightAndAwait()
                        if (!stillOnLoggedSet()) return
                    }
                    if (isWeightCurrentlyEngaged()) {
                        _effectsFlow.tryEmit(
                            KioskEffect.ShowMessage("Set logged, but the weight is still on. Turn it off and check the partner's weight.")
                        )
                    } else {
                        beforeFreeLiftPartnerSendForTest?.invoke()
                        // Sent, or owed while the board link is down: for the partner rotated to only,
                        // and only while the logged set is still shown, checked with the send under
                        // telemetryLock (an exercise change applies under it, and sends its own weight).
                        // As it may go out now (deliverableCommand): experimental modes may have been turned off since.
                        sendLifterWeight(rotation.rotatedToUserId, workIn = true, stillValid = stillOnLoggedSet) {
                            val c = deliverableCommand(rotationLoad)
                            setWeightTracked(
                                c.weightLb, c.mode, c.modifierPct, allowWhileEngaged = false,
                                askedModifierPct = c.askedModifierPct, askedWeightLb = c.askedWeightLb,
                                sizedUnderMaxLb = c.sizedUnderMaxLb
                            )
                        }
                    }
                }
            } else {
                if (!stillOnLoggedStep(updatedUi)) {
                    holdLoggedStep()
                    return
                }
                val nextIdx = loggedIdx + 1
                if (nextIdx < loggedSteps.size) {
                    val nextStep = loggedSteps[nextIdx]
                    val nextEx = updatedUi.exercises.firstOrNull { it.id == nextStep.exerciseId }
                    // Each step's attachment is the routine item's pick, then the lifter's default,
                    // then the exercise's own. The logged step's is the one the motor was given for
                    // it (a pick made on it included). The next step's resolves for whoever the engine
                    // says lifts now: the rotated partner, in Work-In (a switch back while the history
                    // loaded makes effectiveUid stale).
                    val loggedAttachment = synchronized(telemetryLock) { attachmentOwedFor(exercise, ui) }
                    fun nextAttachment(): String? = nextEx?.let {
                        val liftUid = localEngine.getSessionState().activeUserId.ifBlank { effectiveUid }
                        _uiStateFlow.value.accessoryFor(it, nextStep, liftUid)
                    }
                    // Nor what the motor is to end up on for the logged step now: a lifter switch or a
                    // default saved while the set was saved can have applied (or the gate still hold)
                    // another attachment, declared as the step's own. The next step's must replace it,
                    // never be shown on top of it.
                    fun changesExercise(next: String?): Boolean = nextStep.exerciseId != exercise.id ||
                        (next != null && synchronized(telemetryLock) {
                            listOfNotNull(
                                loggedAttachment,
                                attachmentOwedFor(exercise, _uiStateFlow.value),
                                motorAccessoryGate.pending
                            ).any { !next.equals(it, ignoreCase = true) }
                        })
                    // The load for the next set: after a rotation, while the partner rotated to lifts, their load
                    // for the next step when it differs from the logged set, else the rotation's (as before);
                    // otherwise the step's template, for whoever lifts. Compare what setWeight would actually send
                    // (within the daemon's weight range).
                    // A fixed step its typed weight; an AUTO step the lifter's Auto-Adjust weight, with this set's
                    // adjustment (noted above, under the lock). Not after a rotation, while the partner rotated to
                    // lifts ([partnerTurn]): the rotation decides it.
                    // Resolved again at the final check below, for whoever lifts then (a lifter switched to
                    // while the set was saved has their own AUTO weight).
                    // After a rotation the rotation decides the load: nothing worked out (or held) for the logger
                    var nextStepWeightLb = if (rotation != null) {
                        nextStep.targetWeightLb
                    } else {
                        synchronized(telemetryLock) { routineStepWeightLocked(user.id, nextStep) }
                    }
                    fun stepChangesLoad(weightLb: Double): Boolean {
                        val next = loadingFor(nextStep.exerciseId) { weightCommandFor(weightLb, nextStep.mode, nextStep.modifierPct) }
                        val current = _telemetryFlow.value
                        return next.weightLb != current.targetWeightLb ||
                            next.mode != current.profileMode ||
                            next.modifierPct != current.modifierPct
                    }
                    // After a rotation, the next step is the rotated partner's while they are still the one who
                    // lifts. If the lifter picked someone else in the pair before the advance (themselves, say),
                    // the advance is a solo one for whoever lifts now: that step's own load for them, never the
                    // partner's, nor nothing (the motor would keep the partner's load under that step).
                    fun partnerTurn(): Boolean = rotation != null && onRotatedLifter()
                    // The partner's weight for that step couldn't be worked out ([PartnerRotation.nextStepLookupFailed]):
                    // the logged step is held, with their weight for it, never the next step shown over that load.
                    // That weight still goes out if it hasn't yet (the engine's send found the weight on, say),
                    // on the logged step's attachment, so the held step has the partner's load.
                    fun partnerNextStepUnknown(): Boolean = rotation?.nextStepLookupFailed == true && partnerTurn()
                    // Side 1 -> Side 2 of a set: same exercise, attachment and load, so nothing goes to
                    // the motor, but the lifter turns around or swaps hands. That needs the weight
                    // off, and the kiosk doesn't turn it off by itself here (nor ever engages it):
                    // with the weight still on, the logged step is held until the lifter turns it
                    // off and taps Next ([SET_LOGGED_SWITCH_SIDES]). Side 2 keeps the load and the
                    // attachment Side 1 was done with (also ones the lifter picked by hand, or an AUTO
                    // weight Auto-Adjust would move after Side 1): both sides of a set alike. Not after a
                    // Work-In rotation (a Side 1 set starts none) or for another lifter picked
                    // meanwhile: the step's own load for them is checked as for any step.
                    val sideSwitch = PerSide.isSideSwitch(loggedSteps.getOrNull(loggedIdx), nextStep)
                    fun keepsSideLoad(): Boolean =
                        sideSwitch && rotation == null && _uiStateFlow.value.activeUser?.id == user.id
                    val changesLoad = when {
                        keepsSideLoad() -> false
                        !partnerTurn() -> stepChangesLoad(nextStepWeightLb)
                        partnerNextStepLoad != null -> partnerNextStepOwed()
                        else -> rotationWeightOwed
                    }
                    // Safety invariant: never switch exercise, attachment or weight under load, and
                    // never show the next step without them. The set may have been logged with the
                    // weight still on (button or Auto-Complete timer), so turn it off first, and
                    // advance only once it reads off (stepRoutine does the same).
                    val needsWeightOff = when {
                        partnerNextStepUnknown() -> changesLoad
                        keepsSideLoad() -> false
                        else -> changesExercise(nextAttachment()) || changesLoad
                    }
                    if (needsWeightOff && loadBlockedNow()) {
                        disableWeightForChange()
                    }
                    // The next step's attachment and weight, sent before it is shown. Not SENT if refused
                    // (the weight reads on again, see applyExerciseChange for how, or the kiosk locked),
                    // or if no link carried it while there is a motor (sendAttachmentAndWeight).
                    // The next step's attachment applies after a partner rotation too, when it differs.
                    // With nothing needing the weight off, that attachment is the logged step's own:
                    // the weight isn't turned off if it comes on during the send.
                    // The weightIntentSeq the partner's next-step load took as it went out, if it did.
                    var partnerNextStepSeq: Long? = null
                    // Whether that send was the partner's rotation weight kept for the next step (no load of its own).
                    var keptRotationWeight = false
                    val sendNextStep = { nextAccessory: String?, changesAttachment: Boolean, needsOff: Boolean, nextStepLoadOwed: Boolean, forPartner: Boolean ->
                        sendAttachmentAndWeight(
                            nextAccessory?.takeIf { !forPartner || changesAttachment },
                            // The step shown after the advance: the logged one when the partner's next step is unknown.
                            loadFor = if (forPartner && rotation?.nextStepLookupFailed == true) exercise.id else nextStep.exerciseId,
                            disengageIfRefused = needsOff
                        ) {
                            when {
                                rotation == null || !forPartner -> setWeightTracked(
                                    nextStepWeightLb, nextStep.mode, nextStep.modifierPct,
                                    allowWhileEngaged = false, owedIfLinkLost = false
                                )
                                // For the partner rotated to only: their load for the next step, in its mode and %
                                partnerNextStepLoad != null -> if (nextStepLoadOwed) {
                                    sendLifterWeight(rotation.rotatedToUserId, workIn = true, stillValid = onRotatedLifter) {
                                        setWeightTracked(
                                            partnerNextStepLoad.weightLb, partnerNextStepLoad.mode, partnerNextStepLoad.modifierPct,
                                            allowWhileEngaged = false, owedIfLinkLost = false,
                                            askedModifierPct = partnerNextStepLoad.askedModifierPct,
                                            askedWeightLb = partnerNextStepLoad.askedWeightLb,
                                            sizedUnderMaxLb = partnerNextStepLoad.sizedUnderMaxLb
                                        ).also { partnerNextStepSeq = it.seq }
                                    }
                                } else {
                                    WeightSendResult(MotorSend.SENT, null)
                                }
                                // For the partner rotated to only.
                                rotationLoad != null && rotationWeightOwed -> sendLifterWeight(rotation.rotatedToUserId, workIn = true, stillValid = onRotatedLifter) {
                                    // As it may go out now: experimental modes may have been turned off since
                                    val c = deliverableCommand(rotationLoad)
                                    setWeightTracked(
                                        c.weightLb, c.mode, c.modifierPct,
                                        allowWhileEngaged = false, owedIfLinkLost = false,
                                        askedModifierPct = c.askedModifierPct, askedWeightLb = c.askedWeightLb,
                                        sizedUnderMaxLb = c.sizedUnderMaxLb
                                    )
                                }
                                // The partner's rotation weight is the next step's too: nothing more to send.
                                else -> WeightSendResult(MotorSend.SENT, null).also { keptRotationWeight = true }
                            }
                        }
                    }
                    // Only advance if still on the logged step (the user may have moved on, or asked
                    // to, while we waited: Finish, Next, a free exercise). Checked, sent and advanced
                    // in one block, under the lock the kiosk's telemetry frames and a lifter switch's
                    // commit take (see applyExerciseChange for what that doesn't cover), and never
                    // shown unless its attachment and weight were sent. update() may run the lambda
                    // more than once; `advanced` holds the result of the run that was committed.
                    var stillEngaged = false
                    var refused = false
                    var sendResult = MotorSend.SENT
                    var advanced = false
                    var needsOffAtSend = needsWeightOff
                    var nextStepUnknown = false
                    var heldForSwitch = false
                    synchronized(telemetryLock) {
                        // Resolved again, for whoever lifts now: a lifter switched to while the set was
                        // saved (or the weight turned off) may need another attachment, which must not
                        // go out under load either.
                        // Whose the next step is, now (a lifter switch commits under this lock too).
                        val forPartner = partnerTurn()
                        nextStepUnknown = forPartner && rotation?.nextStepLookupFailed == true
                        val nextAccessory = nextAttachment()
                        val keepsSide = keepsSideLoad()
                        // Held on the logged step, its attachment stays; so does Side 1's on Side 2.
                        val changesAttachment = !nextStepUnknown && !keepsSide && changesExercise(nextAccessory)
                        // The partner's next-step load checked here, against what the motor has now: a frame
                        // since (say, one that put the previous load back after a refusal) can change it.
                        val partnerNextStepOwedNow = partnerNextStepOwed()
                        val changesLoadNow = if (forPartner && partnerNextStepLoad != null) {
                            partnerNextStepOwedNow
                        } else if (forPartner) {
                            rotationWeightOwed
                        } else if (keepsSide) {
                            false
                        } else {
                            // The engine's lifter, as onRotatedLifter reads it: after a rotation the UI's copy
                            // can still show the partner.
                            val liftsNow = if (rotation == null) {
                                _uiStateFlow.value.activeUser?.id
                            } else {
                                localEngine.getSessionState().activeUserId.takeIf { it.isNotBlank() }
                            }
                            nextStepWeightLb = routineStepWeightLocked(liftsNow, nextStep)
                            stepChangesLoad(nextStepWeightLb)
                        }
                        needsOffAtSend = changesAttachment || changesLoadNow
                        stillEngaged = loadBlockedNow()
                        // Confirmed off: also not on a stalled stream or a lost board link
                        heldForSwitch = sideSwitch && sideSwitchHeldNow()
                        if (!(needsOffAtSend && stillEngaged) && !heldForSwitch && stillOnLoggedStep(_uiStateFlow.value)) {
                            // Engaged but nothing to change (same exercise and load): nothing to send.
                            // Nor anything to hold for if the weight comes on (or the link drops)
                            // during the send: the step shown keeps its attachment and load either way.
                            changeAttachmentSend = null
                            changeWeightSeqAtStart = null
                            keptRotationWeight = false
                            // The next step's move, for a lowered-load notice said as its load goes out ([noticeBarMove]);
                            // a load held on the logged step is that step's.
                            val nextBar = if (nextStepUnknown) null else { { BarWeight.isBarMove(nextStep.exerciseId, _uiStateFlow.value.exercises) } }
                            // A side switch sends nothing at all: what is still owed for Side 1 stays owed.
                            if (!stillEngaged && !keepsSide) {
                                sendResult = withNoticeBarMove(nextBar) {
                                    sendNextStep(nextAccessory, changesAttachment, needsOffAtSend, partnerNextStepOwedNow, forPartner)
                                }
                            }
                            val sent = !stillEngaged && sendResult == MotorSend.SENT
                            refused = needsOffAtSend && !sent
                            // Only the partner's load for the logged step went out: held there.
                            if (!refused && !nextStepUnknown) {
                                _uiStateFlow.update {
                                    advanced = stillOnLoggedStep(it)
                                    if (advanced) it.copy(currentStepIdx = nextIdx, activeExerciseId = nextStep.exerciseId) else it
                                }
                                if (advanced) {
                                    loggedAwaitingAdvance = null
                                    // The partner's rotation weight is the next step's (the same exercise, mode and %),
                                    // and still the newest asked for: it stays so, not dropped as one owed for the step
                                    // before, and its button hold stays until the motor has it.
                                    if (keptRotationWeight && rotation != null &&
                                        partnerRotationWeightNewestLocked(rotation.rotatedToUserId)
                                    ) changeWeightSeqAtStart = null
                                    noteChangeAttachment()
                                    // The next step shows: a tap from now on is for it.
                                    countCommitted()
                                    // The partner's AUTO weight for it, held when the set was logged: held again now
                                    partnerNextStepHeldFor?.takeIf { forPartner && partnerNextStepLoad != null && it == rotation?.rotatedToUserId }
                                        ?.let { holdPartnerAutoStepLocked(it, nextStep) }
                                } else if (needsOffAtSend) {
                                    // Sent, but a step change was asked for meanwhile: don't leave
                                    // the next step's attachment and load on under the step shown.
                                    disableWeight()
                                    // Nor the partner's load for the next step: theirs for the step
                                    // shown is owed again (unless a newer load came since), so it goes
                                    // back on at the next weight-off frame, or ahead of the kiosk's
                                    // Weight On, if the change asked for doesn't apply.
                                    val sentSeq = partnerNextStepSeq
                                    if (sentSeq != null && rotation != null && rotationLoad != null &&
                                        showsLoggedStep(_uiStateFlow.value) && loggedPairIsCurrent()
                                    ) {
                                        oweShownPartnerLoadLocked(rotation.rotatedToUserId, rotationLoad, sentSeq)
                                    }
                                }
                            }
                        }
                        // Held: the step shown keeps its declared attachment.
                        if (!advanced) restoreChangeDeclaration()
                    }
                    if (!advanced) {
                        // Couldn't confirm the weight is off, or reach the motor: the logged step
                        // stays on screen and nothing more is sent to the motor (if only the weight
                        // wasn't sent, the attachment went out just before, and the weight was turned
                        // off again); Next applies the next step once it is off (or reachable). Not
                        // told if the kiosk locked (that refuses the send too).
                        val notChanged = refused || (needsOffAtSend && stillEngaged)
                        // Held only because the partner's weight for the next step couldn't be worked out (theirs
                        // for the logged step is on): the weight may read off, so the hold never says to turn it
                        // off ([SET_LOGGED_TAP_NEXT]; WEIGHT OFF is a toggle).
                        val lookupHold = nextStepUnknown && !notChanged
                        val unreachable = (refused && sendResult == MotorSend.NO_LINK) || isMotorSoftwareUnreachable()
                        val msg = when {
                            unreachable -> SET_LOGGED_MOTOR_UNREACHABLE
                            lookupHold -> SET_LOGGED_TAP_NEXT
                            heldForSwitch && !needsOffAtSend -> SET_LOGGED_SWITCH_SIDES
                            else -> SET_LOGGED_WEIGHT_ON
                        }
                        // Kept for a later log tap, which shows the motor unreachable again while it is.
                        holdLoggedStep(if (lookupHold) SET_LOGGED_TAP_NEXT else msg)
                        // Told once, why the step is held: the partner's name, unless the motor can't be reached.
                        val told = if (lookupHold && !unreachable) {
                            val partnerName = rotation?.let { r -> updatedUi.users.firstOrNull { it.id == r.rotatedToUserId }?.name }
                            setLoggedPartnerNextStepUnknown(partnerName ?: "Your partner")
                        } else {
                            msg
                        }
                        if ((nextStepUnknown || notChanged || heldForSwitch) && stillOnLoggedStep(_uiStateFlow.value) &&
                            !_uiStateFlow.value.authRequired
                        ) {
                            _effectsFlow.tryEmit(KioskEffect.ShowMessage(told))
                        }
                        return
                    }
                    if (sideSwitch && !_uiStateFlow.value.authRequired) {
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(SWITCH_SIDES_NOW))
                    }
                    // For whoever lifts the step shown now (the partner rotated to, or a lifter picked instead).
                    refreshOverload(localEngine.getSessionState().activeUserId.ifBlank { effectiveUid }, nextStep.exerciseId)
                } else {
                    finishWorkoutInternal(expectedStep = ui, expectedSessionId = sessionId)
                }
            }
        } finally {
            if (committed) beforeLogSetFinishForTest?.invoke()
            // Not counted yet (the workout finished, or an error): counted now, with whatever shows.
            synchronized(telemetryLock) { countCommitted() }
            logSetMutex.unlock()
            if (!committed) onUncommitted?.invoke()
            // Off the hot path: its own coroutine, after the set's follow-up work and the unlock.
            awardSet?.let { awardCelebrations.afterSetLogged(it) }
        }
    }

    /**
     * A set another client logs through the embedded API (Companion, web): saved by [save] (for the
     * lifter it names, else the active one) under [logSetMutex], like the kiosk's own logs, so it
     * can't interleave with one of them. Held only for the save and the bookkeeping below, never
     * across a wait for the motor: a release's auto-log of the lifter's own waits for it, the
     * Auto-Complete timer's is re-armed.
     *
     * It never touches the motor's weight state on its own: no disengage, no advance, no exercise
     * change. Only when it is the set shown (that session, exercise and lifter, and in a routine
     * the step's [setNumber]), and still the same occurrence of that set (no lifter, step or
     * exercise change and no reset since the log began, so not a new set the lifter started after
     * switching away and back, and the same workout session as the one shown then), is that set used up: its held reps reset, the Auto-Complete countdown cancelled, a waiting tap told it was
     * logged ([countCommittedSet]), and a routine step held as logged ([SET_LOGGED_REMOTE]) until
     * the lifter taps Next ([SET_LOGGED_REMOTE_LAST_STEP] on the last step: Finish). The lifter is
     * told at once (that message if the lifter shown next is one the step is held for, else
     * [SET_LOGGED_REMOTE_NOT_HELD]), as their live reps go to 0 under them, unless the kiosk is locked. A Work-In rotation
     * that is due then goes through [switchUser], like a profile tap (a newer one wins), with the partner's weight owed until the weight is off
     * ([applyWorkInWeight]).
     *
     * @param partnerNextStep the step the set is followed by, when a Companion running a routine names it (the
     *   same one [save] passes the engine). While the kiosk runs no routine of its own, a rotation's partner gets
     *   their weight for it in its mode and % ([PartnerRotation.nextStepTargetLb]), as the Companion moves on to
     *   it; a step the kiosk holds as logged keeps the load for the logged exercise, as its own held log does.
     * @param autoStep the AUTO routine step the set was lifted on, when a Companion running a routine names it
     *   ([companionAutoStep]). If the set is the one shown and the kiosk shows no routine, the lift is also
     *   remembered at its rep goal for a lifter with Auto-Adjust ON ([rememberCompanionAutoLocked]), so their
     *   next AUTO set there loads the adjusted weight, as after the kiosk's own AUTO sets. Such a set is also the
     *   exercise's first logged set for Auto-Adjust "First Set Only" ([noteFirstSetLoggedLocked]), with or without
     *   a lift.
     * @param autoPausedReps the reps of that set from before a pause, as the Companion counted it ([RememberedLift.pausedReps]).
     * @return failure ([IllegalStateException], its message for the client) when nothing was
     *   logged: another log still running after [LOG_SET_WAIT_MS], or the routine step shown is
     *   already logged for that lifter and waiting to advance. A set numbered other than the
     *   routine step shown (e.g. set 1 again, after the kiosk logged it and moved to set 2 of the
     *   same exercise) is still saved, as the phone's, but leaves the step shown alone. [save]'s own errors are thrown.
     *   The response names a rotation only if one was started: not if another lifter was picked,
     *   or another switch requested, since the log began, or a switch requested before it was
     *   still on its way (one started can still be dropped, if such a change applies before it
     *   publishes the partner). With Work-In on and no rotation named, it says the partner's turn
     *   is held ([SetLogResponse.partnerTurnHeld]), so the logging web client loads no next step;
     *   except after the active lifter's Side 1 set, which keeps their turn ([PerSide.keepsWorkInTurn]).
     *   The kiosk's state is refreshed ([refreshAppState]) before it returns.
     */
    suspend fun logRemoteSet(
        sessionId: String,
        exerciseId: String,
        userId: String?,
        setNumber: Int,
        partnerNextStep: PartnerNextStep? = null,
        autoStep: RoutineStep? = null,
        autoPausedReps: Int = 0,
        /** The side of a one-side move's set the client logged (1 or 2); null = none or an older client. */
        side: Int? = null,
        save: suspend (lifterId: String?) -> SetLogResponse
    ): Result<SetLogResponse> {
        // A flag, not the result: the timeout can still fire once the block has returned.
        var owned = false
        withTimeoutOrNull(LOG_SET_WAIT_MS) {
            logSetMutex.lock()
            owned = true
        }
        if (!owned) return Result.failure(IllegalStateException(LOG_SET_BUSY))
        // An omitted lifter follows the engine's rule, not simply the active one: the active lifter
        // only for the active session (a set posted to another session is its owner's).
        val explicitLifterId = userId?.takeIf { it.isNotBlank() }
        // The set's lifter: resolved once, at the log (below, inside the try that releases the mutex),
        // and the one both the held-step check and the save use: the active lifter for the active
        // session, else the session's owner. Saved as named, as the kiosk's own logs are. The saved
        // set's own lifter once saved.
        var lifterId: String? = explicitLifterId
        var shown = false
        // The set shown is still the same occurrence of the set shown when the log began (no lifter,
        // step or exercise change and no reset since): not a routine step the lifter came back to
        // by hand (Next, then Prev), a Free Lift exercise they picked, nor the same set after a
        // switch to another lifter and back, while it saved, whose live reps are a new set of theirs,
        // nor a set shown under another workout session when the log began (the session changed to
        // the one logged while it saved).
        var consumed = false
        // The set [consumed] ended ([SetRepTracker.generation] after its reset): the board's reset
        // goes out only while that is still the current set.
        var resetGen = 0L
        var frameAtLog = _telemetryFlow.value
        var switchSeqAtLog = 0L
        var workInLifterAtLog: String? = null
        var pairAtLog: Long? = null
        // No switch still on its way when the log began: a tap made before it, not shown yet, is
        // still the lifter's choice, and the rotation must not overtake it.
        var switchSettledAtLog = false
        var changeSeqAtLog = 0L
        // The last change applied when the log began ([appliedExerciseChangeSeq], which only
        // grows): one applied since, even if it was requested before (a Prev or a server pick
        // waiting for the weight to go off), means the set shown is no longer the one shown then.
        var appliedAtLog = 0L
        // The set's claim when the log began (its key synced to the set shown, as the kiosk's own
        // logs claim theirs): the set's [SetRepTracker.generation] and the session shown then. Any
        // lifter, step or exercise change, or a reset, since then starts a new generation. Rep
        // frames, weight on/off and this remote save do not. A null session (no session yet) still
        // matches the one the first log creates, as in [isClaimCurrent].
        var claimAtLog: SetClaim? = null
        // The routine step held as logged, if [shown]: a Work-In rotation's weight is for that step.
        var stepsAtLog: List<RoutineStep> = emptyList()
        var idxAtLog = 0
        var remoteNoted: RememberedLift? = null
        var remoteNextStep: RoutineStep? = null
        var remoteExerciseName = ""
        // What the lifter is told about the set [consumed] ended, once the locks are released.
        var endedMessage: String? = null
        val resp = try {
            lifterId = explicitLifterId ?: localEngine.setLifterForOmitted(sessionId)
                // No live lifter to check and save it for (the owner's profile is deleted and no live
                // one is active on it): refused, so the held-step check can't be skipped.
                ?: return Result.failure(IllegalStateException(REMOTE_SET_NO_LIFTER))
            var liftAtLog = LiftAtLog.NONE
            // The lift as it was in hand at the log, read with liftAtLog: by the time the set is
            // saved the lifter may have let go and dialled the next set's load.
            var liftFrameAtLog = _telemetryFlow.value
            val alreadyLogged = synchronized(telemetryLock) {
                changeSeqAtLog = exerciseChangeSeq.get()
                appliedAtLog = appliedExerciseChangeSeq
                pairAtLog = localEngine.workInRevision()
                workInLifterAtLog = localEngine.getSessionState().let { if (it.partnerModeEnabled) it.activeUserId else null }
                switchSeqAtLog = switchUserSeq.get()
                switchSettledAtLog = settledSwitchSeq == switchSeqAtLog
                liftFrameAtLog = _telemetryFlow.value
                val ui = _uiStateFlow.value
                claimAtLog = syncSetRepKey(ui).claim
                // The held step, whoever is active now: a Work-In rotation may have moved on from
                // the lifter who logged it, and their second log there is still refused.
                val accessoryAtLog = ui.activeExercise?.takeIf { it.id == exerciseId }?.let { attachmentOwedFor(it, ui) }
                liftAtLog = liftAtLogLocked(liftFrameAtLog, ui, accessoryAtLog)
                ui.sessionState.activeSessionId == sessionId && ui.activeExerciseId == exerciseId &&
                    (ui.routineSteps.isEmpty() || ui.currentStep.isStepFor(setNumber, side)) &&
                    loggedAwaitingAdvance?.isShownFor(ui, lifterId) == true
            }
            if (alreadyLogged) return Result.failure(IllegalStateException(REMOTE_SET_ALREADY_LOGGED))
            // The lifter the held-step check above tested, not one resolved again at the write: a
            // turn change in between must not log the set for a lifter that check didn't cover.
            // Also when the save fails: the set may be saved even so (see logCompletedSetInternal's failure).
            val saved = try {
                save(lifterId)
            } finally {
                _setsLoggedFlow.update { it + 1 }
            }
            noteSessionSet(saved.setLog)
            lifterId = saved.setLog.userId
            // Newest from its save on: a kiosk set saved before its celebration ([noteSetLoggedElsewhere]) is newer.
            awardCelebrations.noteSetSaved(saved.setLog.id)
            // As for the kiosk's own logs: a Side 1 set's rest is the switch, and in Free Lift the side
            // tag of the move shown moves to the other side.
            val savedSide = saved.setLog.side
            _uiStateFlow.update { now ->
                val inRoutine = now.routineSteps.isNotEmpty()
                val ownSession = now.sessionState.activeSessionId == sessionId
                now.copy(
                    // Only for the Side 1 shown; another workout's set says nothing about the rest shown.
                    restIsSideSwitch = if (ownSession) {
                        inRoutine && savedSide == 1 && now.currentStep?.side == 1 &&
                            now.currentStep?.setNumber == setNumber && now.activeExerciseId == exerciseId
                    } else {
                        now.restIsSideSwitch
                    },
                    // Only for the lifter whose turn it is: their next set is the one the tag is for.
                    freeLiftSide = if (ownSession && !inRoutine && savedSide != null && now.activeExerciseId == exerciseId &&
                        now.activeUser?.id == saved.setLog.userId
                    ) {
                        PerSide.otherSide(exerciseId, savedSide).copy(userId = saved.setLog.userId)
                    } else {
                        now.freeLiftSide
                    }
                )
            }
            synchronized(telemetryLock) {
                val ui = _uiStateFlow.value
                shown = ui.showsSet(sessionId, exerciseId, lifterId, setNumber, side)
                // Synced again: a lifter switch published but not yet applied to the tracker counts.
                // Same generation and same workout session, the rule [isClaimCurrent] applies to
                // queued logs (not called here, as it skips this sync).
                val claimNow = syncSetRepKey(ui).claim
                val atLog = claimAtLog!!
                consumed = shown && appliedExerciseChangeSeq == appliedAtLog &&
                    claimNow.generation == atLog.generation &&
                    SetRepTracker.isSameWorkout(atLog.sessionId, claimNow.sessionId)
                stepsAtLog = ui.routineSteps
                idxAtLog = ui.currentStepIdx
                if (shown) {
                    // Not a step the lifter came back to while it saved: theirs to log again.
                    if (ui.routineSteps.isNotEmpty() && consumed) {
                        val lastStep = ui.currentStepIdx == ui.routineSteps.lastIndex
                        holdStepAsLogged(
                            ui.routineSteps, ui.currentStepIdx, ui.activeExerciseId, lifterId, changeSeqAtLog,
                            if (lastStep) SET_LOGGED_REMOTE_LAST_STEP else SET_LOGGED_REMOTE
                        )
                    }
                    if (consumed) countCommittedSet(setKeyOf(ui))
                    frameAtLog = _telemetryFlow.value
                    // The set this log ends ([consumed]), before its lift is noted below: a held load landing after
                    // this section would move the dial off frameAtLog ([dropHeldLoadOfLoggedSetLocked])
                    val shownStep = ui.currentStep
                    if (consumed && shownStep != null) lifterId?.let { dropHeldLoadOfLoggedSetLocked(it, shownStep) }
                    remoteNextStep = ui.routineSteps.getOrNull(ui.currentStepIdx + 1)
                    ui.activeExercise?.let { ex ->
                        remoteExerciseName = ex.name
                        remoteNoted = rememberLoggedLocked(
                            lifterId, ex, ui.currentStep, liftFrameAtLog, liftAtLog.accessory ?: attachmentOwedFor(ex, ui),
                            saved.setLog.repsCompleted, liftAtLog, loggedLift = null, setGenerationAtLog = atLog.generation
                        )
                        noteFirstSetLoggedLocked(lifterId, ex.id, ui.currentStep)
                    }

                    // A Companion-run routine's AUTO set: also its AUTO weight's memory (the kiosk shows no step).
                    val autoSide = autoStep?.copy(setNumber = setNumber, side = side)
                    remoteNoted = remoteNoted?.let { rememberCompanionAutoLocked(it, autoSide, autoPausedReps, ui) }
                    if (autoSide != null && ui.routineSteps.isEmpty()) {
                        noteSideLoggedLocked(
                            lifterId, autoSide, saved.setLog.repsCompleted, autoPausedReps, remoteNoted?.liftId ?: 0L
                        )
                    }
                    // With no lift to remember, still its exercise's first logged set for "First Set Only". After the
                    // lift above, which the gate admits as the first set when there is one.
                    if (ui.routineSteps.isEmpty()) ui.activeExercise?.let { noteFirstSetLoggedLocked(lifterId, it.id, autoStep) }
                }
                if (consumed) {
                    // The set's reps and countdown are used up, in the same locked check that
                    // found it still shown: a step change applied just after it, and reps of the
                    // next set, are never cleared with them. The held set ends (and an open rep
                    // prompt for it closes) even while the kiosk is locked.
                    cancelAutoCompleteLocked()
                    resetSetRepsLocked()
                    resetGen = setRepTracker.generation
                    // The held step's wording only for a lifter it is held for: the one who logged, or
                    // a Work-In rotation's partner who logged it already (back to the first lifter once
                    // everyone has). A partner still to lift there has their own set to do.
                    val held = loggedAwaitingAdvance?.takeIf { it.isShownFor(ui, lifterId) }
                    val shownNext = saved.partnerRotation?.rotatedToUserId ?: lifterId
                    endedMessage = held?.takeIf { shownNext in it.userIds }?.message ?: SET_LOGGED_REMOTE_NOT_HELD
                }
            }
            afterRemoteLogResetForTest?.invoke()
            // The motor's counter too (it needs the unlocked kiosk), but only for the set this log
            // ended. Once a new set has begun since (a step, exercise or user change, another log or
            // Reset Reps), a late reset would zero the board under that set's reps, and the next rep
            // would replace its held count with a lower one (mock mode). That change already sent its
            // own reset, or the tracker's baseline covers it. The check and the send are one step
            // under telemetryLock, which every new set's reset takes: the send only queues on the
            // socket (as the weight sends made under this lock do), so nothing waits on I/O here.
            if (consumed) synchronized(telemetryLock) {
                if (setRepTracker.generation == resetGen) resetBoardReps()
            }
            saved
        } finally {
            logSetMutex.unlock()
        }
        // Told at once, not only when the lifter next taps Log Set: the reps they were lifting just
        // went to 0. Not while the kiosk is locked (a Log Set tap after unlocking still says the step
        // is held), and the held step's wording only while that step is still shown.
        endedMessage?.let { msg ->
            val ui = _uiStateFlow.value
            if (!ui.authRequired) {
                val stillOnStep = ui.routineSteps === stepsAtLog && ui.currentStepIdx == idxAtLog && ui.activeExerciseId == exerciseId
                val told = if (msg == SET_LOGGED_REMOTE_NOT_HELD || stillOnStep) msg else SET_LOGGED_REMOTE_NOT_HELD
                _effectsFlow.tryEmit(KioskEffect.ShowMessage(told))
            }
        }
        // The saved set (rest timer, history) reaches the kiosk's state before a rotation's switch
        // publishes the next lifter: a refresh read before that switch and applied after it would
        // put the previous lifter back on screen.
        if (shown) announceWeightChange(remoteNoted, remoteNextStep, resp.partnerRotation == null, remoteExerciseName)
        refreshAppState()
        // Only for the set still shown as logged ([consumed]): not one the lifter came back to or
        // picked while it saved, whose live reps are a new set of theirs.
        val rotation = resp.partnerRotation?.takeIf { consumed }
        // The partner's weight for the Companion's next step, when it differs from the set and the kiosk shows no
        // routine of its own (the set shown is not a step it holds as logged): the Companion moves on to that step.
        // An experimental one only while the owner is opted in (the router checked it as the log came in, but the owner
        // can opt out since): setWeight would refuse it and owe it, and the previous lifter's weight would stay on. Read
        // once here, the rotation's choice, which the response reports; without it, the set's load goes out. The switch
        // reads it again as it applies the load, so a refused command never goes out: after an opt-out from here on it
        // loads the set's instead, while the response still states the weight the rotation chose (as server-app's does).
        val nextStepAllowed = { c: WeightCommand -> !Units.isExperimentalMode(c.mode) || prefs.experimentalModesEnabled }
        val nextStepLoad = rotation?.nextStepTargetLb?.takeIf { stepsAtLog.isEmpty() }?.let { lb ->
            partnerNextStep?.let { loadingFor(it.exerciseId) { weightCommandFor(lb, it.mode, it.modifierPct) } }
        }?.takeIf(nextStepAllowed)
        if (rotation != null) beforeRemoteRotationForTest?.invoke()
        val rotated = rotation != null && switchUser(
            rotation.rotatedToUserId,
            // Not over a lifter picked since the log began (a profile tap during the save or the
            // refresh above): still the lifter who logged, and no switch requested since. Nor over
            // a tap made before the log began that isn't shown yet (still on its way). Nor once
            // a step, exercise or workout change has applied since, or the kiosk no longer shows
            // that set (read under telemetryLock, where those apply).
            onlyIf = { switchSeqBefore ->
                pairAtLog != null && localEngine.workInRevision() == pairAtLog &&
                    localEngine.getSessionState().activeUserId == lifterId &&
                    switchSeqBefore == switchSeqAtLog && switchSettledAtLog && settledSwitchSeq == switchSeqBefore &&
                    _uiStateFlow.value.activeUser?.id == lifterId &&
                    appliedExerciseChangeSeq == appliedAtLog &&
                    _uiStateFlow.value.showsSet(sessionId, exerciseId, lifterId, setNumber, side)
            }
        ) {
            // Still the set that was logged (in a routine, the step held as logged), for the lifter
            // rotated to, with nothing changed since: never this exercise's partner weight on another
            // choice made since. In the mode and % the set was logged at, or the Companion's next step's.
            val ui = _uiStateFlow.value
            val frame = _telemetryFlow.value
            val load = nextStepLoad?.takeIf(nextStepAllowed)
                ?: weightCommandFor(rotation.targetWeightLb, frame.profileMode, frame.modifierPct)
            load.takeIf {
                localEngine.workInRevision() == pairAtLog &&
                    ui.routineSteps === stepsAtLog && ui.currentStepIdx == idxAtLog &&
                    ui.activeExerciseId == exerciseId &&
                    ui.sessionState.activeSessionId == sessionId &&
                    frame.targetWeightLb == frameAtLog.targetWeightLb &&
                    frame.profileMode == frameAtLog.profileMode &&
                    frame.modifierPct == frameAtLog.modifierPct
            }
        }
        // Answered with the weight loaded for the partner, as server-app answers it. The load goes out only while the
        // logged exercise is still shown (above), so on an off-Tonal one it is the motor's lowest weight (setWeight
        // works it out for the exercise shown), whatever the rotation or the next step asked for.
        val applied = rotation?.takeIf { rotated }?.let { r ->
            when {
                loadingFor(exerciseId) { offTonalLoad() } -> r.copy(targetWeightLb = _uiStateFlow.value.weightLimits.minLb)
                nextStepLoad != null -> r.copy(targetWeightLb = nextStepLoad.weightLb)
                else -> r
            }
        }
        // Work-In is on, but this log moved no one (the lifter it logged for isn't the active one,
        // say a second client's log of a set the first already rotated, or its rotation didn't
        // apply): the logging web client must not load its next step over the partner's turn.
        // A Side 1 set of the active lifter rotates no one by design (they do Side 2 next): their turn,
        // not the partner's, so the web client goes on to Side 2.
        val turnHeld = applied == null && synchronized(telemetryLock) {
            val now = localEngine.getSessionState()
            val keptTurn = PerSide.keepsWorkInTurn(resp.setLog.side) && now.activeUserId == lifterId
            !keptTurn && (
                rotation != null || (now.partnerModeEnabled && now.partnerUserIds.size >= 2) ||
                    // Switching outside the pair ends Work In but keeps its roster. Deletion removes the lifter.
                    (workInLifterAtLog in now.partnerUserIds && now.activeUserId != workInLifterAtLog)
                )
        }
        return Result.success(resp.copy(partnerRotation = applied, partnerTurnHeld = turnHeld))
    }

    /** Runs in [logRemoteSet] once its locked check after the save is done, before the board's rep reset. */
    internal var afterRemoteLogResetForTest: (suspend () -> Unit)? = null

    /** Runs in [logRemoteSet] after its refresh, just before a due Work-In rotation's switch. */
    internal var beforeRemoteRotationForTest: (suspend () -> Unit)? = null

    /**
     * The set of [sessionId]'s [exerciseId] for [lifterId] is the one on screen: in a routine, also
     * numbered as the step shown ([setNumber]), since consecutive steps can share the exercise, and on
     * the same side of a per-side set ([isStepFor]).
     */
    private fun KioskUiState.showsSet(sessionId: String, exerciseId: String, lifterId: String?, setNumber: Int, side: Int?): Boolean =
        sessionState.activeSessionId == sessionId && activeExerciseId == exerciseId && lifterId != null && activeUser?.id == lifterId &&
            (routineSteps.isEmpty() || currentStep.isStepFor(setNumber, side))

    /**
     * Whether a client's set [setNumber] (on [side], if it says) is for this routine step. Side 1 and
     * Side 2 of a set share its number, so a side named by both must match too; a client that names
     * none (an older one) matches either side, as before.
     */
    private fun RoutineStep?.isStepFor(setNumber: Int, side: Int?): Boolean =
        this != null && this.setNumber == setNumber && (side == null || this.side == null || this.side == side)

    /**
     * Under [telemetryLock]: a saved set of the set [setKey] ([setKeyOf]) shows as logged
     * ([committedSetSeq]), so a tap waiting for it doesn't log it again ([isTapStillOpen]).
     */
    private fun countCommittedSet(setKey: String) {
        lastCommittedSetKey = setKey
        committedSetSeq.incrementAndGet()
    }

    /**
     * Under [telemetryLock]: the routine step [idx] of [steps] (by identity), on [exerciseId], is
     * held as logged for [userId], and for anyone it is already held for ([loggedAwaitingAdvance],
     * told [message]) while it is still the
     * step shown. Unless a change applied since [changeSeqAtLog] (the [exerciseChangeSeq] when the
     * set was logged): then the lifter came back to this step themselves (e.g. Next, then Prev,
     * with the weight off), and it is theirs to log again.
     */
    private fun holdStepAsLogged(
        steps: List<RoutineStep>,
        idx: Int,
        exerciseId: String?,
        userId: String,
        changeSeqAtLog: Long,
        message: String
    ) {
        val now = _uiStateFlow.value
        if (now.routineSteps === steps && now.currentStepIdx == idx && now.activeExerciseId == exerciseId &&
            appliedExerciseChangeSeq <= changeSeqAtLog
        ) {
            // The same step of the same run still held: one more lifter logged it.
            val prev = loggedAwaitingAdvance
            val userIds = if (prev != null && prev.steps === steps && prev.idx == idx && prev.exerciseId == exerciseId) {
                prev.userIds + userId
            } else {
                setOf(userId)
            }
            loggedAwaitingAdvance = LoggedStep(steps, idx, exerciseId, userIds, message)
        }
    }

    fun finishWorkout() {
        scope.launch { finishWorkoutInternal() }
    }

    fun pauseWorkout() {
        scope.launch { pauseWorkoutInternal() }
    }

    fun resumePausedWorkout(sessionId: String? = null) {
        scope.launch { resumePausedWorkoutInternal(sessionId) }
    }

    fun discardWorkout() {
        scope.launch { discardWorkoutInternal(null) }
    }

    fun discardPausedWorkout(sessionId: String? = null) {
        scope.launch {
            val targetId = sessionId ?: _uiStateFlow.value.sessionState.pausedWorkout?.sessionId ?: return@launch
            discardWorkoutInternal(targetId)
        }
    }

    private suspend fun pauseWorkoutInternal() {
        if (isWeightCurrentlyEngaged()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Turn weight off before pausing workout"))
            return
        }
        val (sessionId, stepIndex, exerciseId) = synchronized(telemetryLock) {
            val cur = _uiStateFlow.value
            val sid = cur.sessionState.activeSessionId ?: return@synchronized Triple(null, null, null)
            finishHolds++
            finishEpoch++
            lastAutoLoggedStepKey = null
            loggedAwaitingAdvance = null
            pendingAttachmentResend = null
            lifterAttachmentPick = null
            bumpWeightIntent()
            val stepIdx = if (cur.routineSteps.isNotEmpty()) cur.currentStepIdx else null
            val exId = cur.activeExerciseId
            _uiStateFlow.update {
                it.copy(
                    activeTemplateName = null,
                    routineSteps = emptyList(),
                    currentStepIdx = 0,
                    sessionState = it.sessionState.copy(activeSessionId = null, restTimerEndsAt = null)
                )
            }
            Triple(sid, stepIdx, exId)
        }
        if (sessionId == null) return
        cancelAutoComplete()
        try {
            disableWeight()
            skipRestTimer()
            runCatching { localEngine.pauseSession(sessionId, stepIndex, exerciseId) }
        } finally {
            synchronized(telemetryLock) {
                autoCompleteTimer.discardReps()
                autoCompleteFired = null
                autoCompleteTickSec = 0
                finishHolds--
            }
            _uiStateFlow.update {
                it.copy(
                    autoCompleteCountdown = null,
                    sessionState = localEngine.getSessionState()
                )
            }
        }
        resetSetReps()
        notifyDirtySync()
        _effectsFlow.tryEmit(KioskEffect.ShowMessage("Workout paused — resume anytime"))
    }

    private class MotorLoadSnapshot(
        val exerciseId: String?,
        val accessory: String?,
        val weightLb: Double,
        val mode: String,
        val modifierPct: Int
    )

    private fun snapshotCurrentMotorLoadLocked(): MotorLoadSnapshot {
        val t = _telemetryFlow.value
        val ex = _uiStateFlow.value.activeExercise
        return MotorLoadSnapshot(
            exerciseId = ex?.id,
            accessory = ex?.let { attachmentOwedFor(it) },
            weightLb = t.targetWeightLb,
            mode = t.profileMode,
            modifierPct = t.modifierPct
        )
    }

    private fun restorePreviousMotorLoadLocked(snapshot: MotorLoadSnapshot?) {
        restoreChangeDeclaration()
        if (snapshot != null) {
            if (snapshot.accessory != null) {
                declareAccessory(snapshot.accessory)
                setAccessory(snapshot.accessory, allowWhileEngaged = false)
            }
            if (snapshot.weightLb in Units.MIN_WEIGHT_LB..Units.MAX_WEIGHT_LB) {
                loadingFor(snapshot.exerciseId) {
                    setWeightTracked(
                        snapshot.weightLb,
                        snapshot.mode,
                        snapshot.modifierPct,
                        allowWhileEngaged = false,
                        owedIfLinkLost = true,
                        byLifter = false
                    )
                }
            }
        }
        syncOffTonalHoldLocked()
    }

    private suspend fun resumePausedWorkoutInternal(explicitSessionId: String?) {
        val initialRefusal = synchronized(telemetryLock) { remoteChangeRefusal() }
        if (initialRefusal != null) {
            val msg = if (initialRefusal == RemoteRefusal.WEIGHT_ON) {
                "Turn weight off before resuming workout"
            } else {
                changeRefusedMessage(null)
            }
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
            return
        }
        val targetId = explicitSessionId ?: _uiStateFlow.value.sessionState.pausedWorkout?.sessionId ?: return
        val request = exerciseChangeSeq.incrementAndGet()
        val peeked = runCatching { localEngine.peekPausedSession(targetId) }.getOrNull()
        if (peeked == null) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Paused workout is no longer available"))
            return
        }
        val tpl = peeked.template ?: peeked.session.templateId?.let { id ->
            _uiStateFlow.value.templates.firstOrNull { it.id == id }
        }
        val steps = tpl?.let { t ->
            val blocks = t.blocks.ifEmpty {
                runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(t.blocksJson) }.getOrDefault(emptyList())
            }
            Units.flattenTemplateBlocks(blocks, Units.oneSideLookup(_uiStateFlow.value.exercises))
        }.orEmpty()
        val clampedIdx = if (steps.isNotEmpty()) {
            (peeked.stepIndex ?: 0).coerceIn(0, steps.lastIndex)
        } else {
            0
        }
        val step = steps.getOrNull(clampedIdx)
        val resumeExerciseId = step?.exerciseId ?: peeked.exerciseId
        val uid = peeked.session.userId.ifBlank { _uiStateFlow.value.activeUser?.id.orEmpty() }
        if (uid.isNotBlank()) loadPreferredAccessories(listOf(uid))
        val prs0 = if (step != null && uid.isNotBlank() && step.autoWeight && (autoAdjustFor(uid) || step.programLoadPct != null)) {
            runCatchingCancellable { localEngine.getPrs(uid) }.getOrNull()
        } else null
        val ex0 = resumeExerciseId?.let { exId -> _uiStateFlow.value.exercises.firstOrNull { it.id == exId } }
        val freeLiftPrs = if (step == null && ex0 != null) {
            if (uid.isNotBlank()) runCatchingCancellable { localEngine.getPrs(uid) }.getOrNull()
            else _uiStateFlow.value.prs
        } else null
        var sendResult = MotorSend.SENT
        var refusalInSend: RemoteRefusal? = null
        var prevMotorLoad: MotorLoadSnapshot? = null
        resumeInFlightCount.incrementAndGet()
        try {
            val setupOk = synchronized(telemetryLock) {
                if (exerciseChangeSeq.get() != request || loadBlockedNow()) return@synchronized false
                val blocked = remoteChangeRefusal()
                if (blocked != null) {
                    refusalInSend = blocked
                    return@synchronized false
                }
                prevMotorLoad = snapshotCurrentMotorLoadLocked()
                val nextUi = _uiStateFlow.value.let {
                    it.copy(
                        activeTemplateName = if (steps.isNotEmpty()) tpl?.name else null,
                        routineSteps = steps,
                        currentStepIdx = clampedIdx,
                        freeLiftSide = if (steps.isNotEmpty()) FreeLiftSide() else it.freeLiftSide,
                        activeExerciseId = resumeExerciseId ?: it.activeExerciseId
                    )
                }
                val sent = withNoticeBarMove({ nextUi.activeBarMove }) {
                    if (step != null) {
                        val accessory = ex0?.let { _uiStateFlow.value.accessoryFor(it, step, uid) }
                        sendResult = sendAttachmentAndWeight(accessory, loadFor = step.exerciseId, disengageIfRefused = true) {
                            setWeightTracked(
                                routineStepWeightLocked(uid, step, prs0), step.mode, step.modifierPct,
                                allowWhileEngaged = false, owedIfLinkLost = false
                            )
                        }
                        sendResult == MotorSend.SENT
                    } else if (ex0 != null) {
                        val pr = freeLiftPrs?.firstOrNull { it.exerciseId == ex0.id }
                        val suggested = if (pr != null && pr.maxWeightLb > 0) {
                            (round((pr.maxWeightLb * 0.85) / 5.0) * 5.0)
                                .coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
                        } else null
                        val now = _uiStateFlow.value
                        val settings = freeLiftSettingsLocked(uid.ifBlank { now.activeUser?.id }, ex0, suggested)
                        sendResult = sendAttachmentAndWeight(now.accessoryFor(ex0), loadFor = ex0.id, disengageIfRefused = true) {
                            sendFreeLiftLoad(settings)
                        }
                        sendResult == MotorSend.SENT
                    } else {
                        true
                    }
                }
                if (!sent) {
                    restoreChangeDeclaration()
                    syncOffTonalHoldLocked()
                    return@synchronized false
                }
                true
            }
            if (!setupOk) {
                if (exerciseChangeSeq.get() == request && !_uiStateFlow.value.authRequired) {
                    val msg = changeRefusedMessage(if (refusalInSend != null) null else sendResult)
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(msg))
                }
                return
            }
            if (exerciseChangeSeq.get() != request) {
                return
            }
            val resumeResult = runCatching {
                localEngine.resumeSessionChecked(targetId, expectedCheckpoint = peeked.checkpoint)
            }.getOrNull()
            if (resumeResult !is com.swonal.kiosk.db.SwonalDatabase.ResumeSessionResult.Resumed) {
                synchronized(telemetryLock) {
                    if (exerciseChangeSeq.get() == request) {
                        restorePreviousMotorLoadLocked(prevMotorLoad)
                    }
                }
                if (resumeResult is com.swonal.kiosk.db.SwonalDatabase.ResumeSessionResult.CheckpointChanged) {
                    runCatching { localEngine.refreshPausedWorkout() }
                    _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) }
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("Paused workout updated — tap Resume again"))
                } else {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage("Paused workout is no longer available"))
                }
                return
            }
            val published = synchronized(telemetryLock) {
                if (exerciseChangeSeq.get() != request) return@synchronized false
                _uiStateFlow.update {
                    it.copy(
                        activeTemplateName = if (steps.isNotEmpty()) tpl?.name else null,
                        routineSteps = steps,
                        currentStepIdx = clampedIdx,
                        freeLiftSide = if (steps.isNotEmpty()) FreeLiftSide() else it.freeLiftSide,
                        activeExerciseId = resumeExerciseId ?: it.activeExerciseId,
                        sessionState = localEngine.getSessionState()
                    )
                }
                syncOffTonalHoldLocked()
                appliedExerciseChangeSeq = request
                lastAutoLoggedStepKey = null
                loggedAwaitingAdvance = null
                dropPendingAutoCompleteFire()
                noteChangeAttachment()
                pendingAttachmentResend = null
                lifterAttachmentPick = null
                bumpWeightIntent()
                cancelAutoCompleteLocked()
                setRepTracker.onSetKey(setKeyOf(_uiStateFlow.value))
                resetSetRepsLocked()
                true
            }
            if (!published) {
                if (localEngine.getSessionState().activeSessionId == targetId) {
                    runCatching { localEngine.pauseSession(targetId, peeked.stepIndex, peeked.exerciseId) }
                    _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) }
                }
                return
            }
        } finally {
            resumeInFlightCount.decrementAndGet()
        }
        notifyDirtySync()
        _effectsFlow.tryEmit(KioskEffect.ShowMessage("Resumed workout"))
    }

    private suspend fun discardWorkoutInternal(explicitSessionId: String?) {
        val activeSid = _uiStateFlow.value.sessionState.activeSessionId
        val targetId = explicitSessionId ?: activeSid ?: return
        val isActive = targetId == activeSid
        if (isActive && isWeightCurrentlyEngaged()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Turn weight off before discarding workout"))
            return
        }
        if (isActive) {
            synchronized(telemetryLock) {
                finishHolds++
                finishEpoch++
                lastAutoLoggedStepKey = null
                loggedAwaitingAdvance = null
                pendingAttachmentResend = null
                lifterAttachmentPick = null
                bumpWeightIntent()
                _uiStateFlow.update {
                    it.copy(
                        activeTemplateName = null,
                        routineSteps = emptyList(),
                        currentStepIdx = 0,
                        sessionState = it.sessionState.copy(activeSessionId = null, restTimerEndsAt = null)
                    )
                }
            }
            cancelAutoComplete()
        }
        val discarded = try {
            if (isActive) {
                disableWeight()
                skipRestTimer()
            }
            runCatching { localEngine.discardSession(targetId) }.getOrDefault(false)
        } finally {
            if (isActive) {
                synchronized(telemetryLock) {
                    autoCompleteTimer.discardReps()
                    autoCompleteFired = null
                    autoCompleteTickSec = 0
                    finishHolds--
                }
            }
            _uiStateFlow.update {
                it.copy(
                    autoCompleteCountdown = if (isActive) null else it.autoCompleteCountdown,
                    sessionState = localEngine.getSessionState()
                )
            }
        }
        if (isActive) resetSetReps()
        if (discarded) {
            dropSummaryPrReads(targetId)
            _uiStateFlow.value.activeUser?.id?.let { uid ->
                runCatching { localEngine.listSessions(uid) }.onSuccess { sessions ->
                    if (_uiStateFlow.value.activeUser?.id == uid) {
                        _uiStateFlow.update { it.copy(recentSessions = sessions) }
                    }
                }
                runCatching { localEngine.getPrs(uid) }.onSuccess { prs ->
                    if (_uiStateFlow.value.activeUser?.id == uid) {
                        _uiStateFlow.update { it.copy(prs = prs) }
                    }
                }
            }
            notifyDirtySync()
            _effectsFlow.tryEmit(KioskEffect.ShowMessage("Workout discarded"))
        }
    }

    sealed class RemotePause {
        data class Paused(val session: WorkoutSession, val pausedWorkout: com.swonal.kiosk.model.PausedWorkoutSummary?) : RemotePause()
        object NotFound : RemotePause()
        data class Refused(val reason: RemoteRefusal) : RemotePause()
    }

    sealed class RemoteResume {
        data class Resumed(val data: com.swonal.kiosk.db.SwonalDatabase.ResumedSessionData) : RemoteResume()
        object NotFound : RemoteResume()
        object CheckpointChanged : RemoteResume()
        data class Refused(val reason: RemoteRefusal) : RemoteResume()
    }

    sealed class RemoteDiscard {
        object Discarded : RemoteDiscard()
        object NotFound : RemoteDiscard()
        data class Refused(val reason: RemoteRefusal) : RemoteDiscard()
    }

    suspend fun pauseSessionUnlessLoaded(sessionId: String, stepIndex: Int?, exerciseId: String?): RemotePause {
        var wasOwned = false
        var resolvedStepIndex = stepIndex
        var resolvedExerciseId = exerciseId
        val refusal = synchronized(telemetryLock) {
            val owned = isShownSession(sessionId)
            wasOwned = owned
            if (owned) {
                remoteChangeRefusal()?.let { return@synchronized it }
                val ui = _uiStateFlow.value
                if (resolvedStepIndex == null && ui.routineSteps.isNotEmpty()) {
                    resolvedStepIndex = ui.currentStepIdx
                }
                if (resolvedExerciseId == null || (stepIndex == null && ui.routineSteps.isNotEmpty())) {
                    resolvedExerciseId = ui.currentStep?.exerciseId ?: ui.activeExerciseId ?: resolvedExerciseId
                }
            }
            null
        }
        if (refusal != null) return RemotePause.Refused(refusal)
        val result = localEngine.pauseSession(sessionId, resolvedStepIndex, resolvedExerciseId) ?: return RemotePause.NotFound
        synchronized(telemetryLock) {
            val currentEngineSid = localEngine.getSessionState().activeSessionId
            val currentUiSid = _uiStateFlow.value.sessionState.activeSessionId
            val stillSameOrCleared = (currentEngineSid == null || currentEngineSid == sessionId) &&
                (currentUiSid == null || currentUiSid == sessionId)
            if (wasOwned && stillSameOrCleared) {
                lastAutoLoggedStepKey = null
                loggedAwaitingAdvance = null
                pendingAttachmentResend = null
                lifterAttachmentPick = null
                bumpWeightIntent()
                cancelAutoCompleteLocked()
                resetSetRepsLocked()
                _uiStateFlow.update {
                    it.copy(
                        activeTemplateName = null,
                        routineSteps = emptyList(),
                        currentStepIdx = 0,
                        autoCompleteCountdown = null,
                        sessionState = localEngine.getSessionState()
                    )
                }
            } else {
                _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) }
            }
        }
        return RemotePause.Paused(result.first, result.second)
    }

    suspend fun resumeSessionUnlessLoaded(sessionId: String): RemoteResume {
        val refusal = synchronized(telemetryLock) { remoteChangeRefusal() }
        if (refusal != null) return RemoteResume.Refused(refusal)
        val request = exerciseChangeSeq.incrementAndGet()
        val peeked = localEngine.peekPausedSession(sessionId) ?: return RemoteResume.NotFound
        val tpl = peeked.template ?: peeked.session.templateId?.let { id ->
            _uiStateFlow.value.templates.firstOrNull { it.id == id }
        }
        val steps = tpl?.let { t ->
            val blocks = t.blocks.ifEmpty {
                runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(t.blocksJson) }.getOrDefault(emptyList())
            }
            Units.flattenTemplateBlocks(blocks, Units.oneSideLookup(_uiStateFlow.value.exercises))
        }.orEmpty()
        val clampedIdx = if (steps.isNotEmpty()) {
            (peeked.stepIndex ?: 0).coerceIn(0, steps.lastIndex)
        } else {
            0
        }
        val step = steps.getOrNull(clampedIdx)
        val resumeExerciseId = step?.exerciseId ?: peeked.exerciseId
        val uid = peeked.session.userId.ifBlank { _uiStateFlow.value.activeUser?.id.orEmpty() }
        if (uid.isNotBlank()) loadPreferredAccessories(listOf(uid))
        val prs0 = if (step != null && uid.isNotBlank() && step.autoWeight && (autoAdjustFor(uid) || step.programLoadPct != null)) {
            runCatchingCancellable { localEngine.getPrs(uid) }.getOrNull()
        } else null
        val ex0 = resumeExerciseId?.let { exId -> _uiStateFlow.value.exercises.firstOrNull { it.id == exId } }
        val freeLiftPrs = if (step == null && ex0 != null) {
            if (uid.isNotBlank()) runCatchingCancellable { localEngine.getPrs(uid) }.getOrNull()
            else _uiStateFlow.value.prs
        } else null
        var sendResult = MotorSend.SENT
        var refusalInSend: RemoteRefusal? = null
        var prevMotorLoad: MotorLoadSnapshot? = null
        resumeInFlightCount.incrementAndGet()
        try {
            val setupOk = synchronized(telemetryLock) {
                if (exerciseChangeSeq.get() != request || loadBlockedNow()) return@synchronized false
                val blocked = remoteChangeRefusal()
                if (blocked != null) {
                    refusalInSend = blocked
                    return@synchronized false
                }
                prevMotorLoad = snapshotCurrentMotorLoadLocked()
                val nextUi = _uiStateFlow.value.let {
                    it.copy(
                        activeTemplateName = if (steps.isNotEmpty()) tpl?.name else null,
                        routineSteps = steps,
                        currentStepIdx = clampedIdx,
                        freeLiftSide = if (steps.isNotEmpty()) FreeLiftSide() else it.freeLiftSide,
                        activeExerciseId = resumeExerciseId ?: it.activeExerciseId
                    )
                }
                val sent = withNoticeBarMove({ nextUi.activeBarMove }) {
                    if (step != null) {
                        val accessory = ex0?.let { _uiStateFlow.value.accessoryFor(it, step, uid) }
                        sendResult = sendAttachmentAndWeight(accessory, loadFor = step.exerciseId, disengageIfRefused = false) {
                            setWeightTracked(
                                routineStepWeightLocked(uid, step, prs0), step.mode, step.modifierPct,
                                allowWhileEngaged = false, owedIfLinkLost = false
                            )
                        }
                        sendResult == MotorSend.SENT
                    } else if (ex0 != null) {
                        val pr = freeLiftPrs?.firstOrNull { it.exerciseId == ex0.id }
                        val suggested = if (pr != null && pr.maxWeightLb > 0) {
                            (round((pr.maxWeightLb * 0.85) / 5.0) * 5.0)
                                .coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
                        } else null
                        val now = _uiStateFlow.value
                        val settings = freeLiftSettingsLocked(uid.ifBlank { now.activeUser?.id }, ex0, suggested)
                        sendResult = sendAttachmentAndWeight(now.accessoryFor(ex0), loadFor = ex0.id, disengageIfRefused = false) {
                            sendFreeLiftLoad(settings)
                        }
                        sendResult == MotorSend.SENT
                    } else {
                        true
                    }
                }
                if (!sent) {
                    restoreChangeDeclaration()
                    syncOffTonalHoldLocked()
                    return@synchronized false
                }
                true
            }
            if (!setupOk) {
                val reason = refusalInSend ?: if (isWeightCurrentlyEngaged()) {
                    RemoteRefusal.WEIGHT_ON
                } else {
                    RemoteRefusal.WEIGHT_STATE_UNKNOWN
                }
                return RemoteResume.Refused(reason)
            }
            if (exerciseChangeSeq.get() != request) {
                return RemoteResume.Refused(
                    if (isWeightCurrentlyEngaged()) RemoteRefusal.WEIGHT_ON else RemoteRefusal.WEIGHT_STATE_UNKNOWN
                )
            }
            val resumeResult = try {
                localEngine.resumeSessionChecked(sessionId, expectedCheckpoint = peeked.checkpoint)
            } catch (t: Throwable) {
                synchronized(telemetryLock) {
                    if (exerciseChangeSeq.get() == request) {
                        restorePreviousMotorLoadLocked(prevMotorLoad)
                    }
                }
                throw t
            }
            val resumed = when (resumeResult) {
                is com.swonal.kiosk.db.SwonalDatabase.ResumeSessionResult.Resumed -> resumeResult.data
                com.swonal.kiosk.db.SwonalDatabase.ResumeSessionResult.CheckpointChanged -> {
                    synchronized(telemetryLock) {
                        if (exerciseChangeSeq.get() == request) {
                            restorePreviousMotorLoadLocked(prevMotorLoad)
                        }
                    }
                    runCatching { localEngine.refreshPausedWorkout() }
                    _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) }
                    return RemoteResume.CheckpointChanged
                }
                com.swonal.kiosk.db.SwonalDatabase.ResumeSessionResult.NotFound -> {
                    synchronized(telemetryLock) {
                        if (exerciseChangeSeq.get() == request) {
                            restorePreviousMotorLoadLocked(prevMotorLoad)
                        }
                    }
                    return RemoteResume.NotFound
                }
            }
            val published = synchronized(telemetryLock) {
                if (exerciseChangeSeq.get() != request) return@synchronized false
                _uiStateFlow.update {
                    it.copy(
                        activeTemplateName = if (steps.isNotEmpty()) tpl?.name else null,
                        routineSteps = steps,
                        currentStepIdx = clampedIdx,
                        freeLiftSide = if (steps.isNotEmpty()) FreeLiftSide() else it.freeLiftSide,
                        activeExerciseId = resumeExerciseId ?: it.activeExerciseId,
                        sessionState = localEngine.getSessionState()
                    )
                }
                syncOffTonalHoldLocked()
                appliedExerciseChangeSeq = request
                lastAutoLoggedStepKey = null
                loggedAwaitingAdvance = null
                dropPendingAutoCompleteFire()
                noteChangeAttachment()
                pendingAttachmentResend = null
                lifterAttachmentPick = null
                bumpWeightIntent()
                cancelAutoCompleteLocked()
                setRepTracker.onSetKey(setKeyOf(_uiStateFlow.value))
                resetSetRepsLocked()
                true
            }
            if (!published) {
                if (localEngine.getSessionState().activeSessionId == sessionId) {
                    runCatching { localEngine.pauseSession(sessionId, peeked.stepIndex, peeked.exerciseId) }
                    _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) }
                }
                return RemoteResume.Refused(
                    if (isWeightCurrentlyEngaged()) RemoteRefusal.WEIGHT_ON else RemoteRefusal.WEIGHT_STATE_UNKNOWN
                )
            }
            return RemoteResume.Resumed(resumed)
        } finally {
            resumeInFlightCount.decrementAndGet()
        }
    }

    suspend fun discardSessionUnlessLoaded(sessionId: String): RemoteDiscard {
        var wasOwned = false
        val refusal = synchronized(telemetryLock) {
            val owned = isShownSession(sessionId)
            wasOwned = owned
            if (owned) remoteChangeRefusal() else null
        }
        if (refusal != null) return RemoteDiscard.Refused(refusal)
        val discarded = localEngine.discardSession(sessionId)
        if (!discarded) return RemoteDiscard.NotFound
        synchronized(telemetryLock) {
            val currentEngineSid = localEngine.getSessionState().activeSessionId
            val currentUiSid = _uiStateFlow.value.sessionState.activeSessionId
            val stillSameOrCleared = (currentEngineSid == null || currentEngineSid == sessionId) &&
                (currentUiSid == null || currentUiSid == sessionId)
            if (wasOwned && stillSameOrCleared) {
                lastAutoLoggedStepKey = null
                loggedAwaitingAdvance = null
                pendingAttachmentResend = null
                lifterAttachmentPick = null
                bumpWeightIntent()
                cancelAutoCompleteLocked()
                resetSetRepsLocked()
                _uiStateFlow.update {
                    it.copy(
                        activeTemplateName = null,
                        routineSteps = emptyList(),
                        currentStepIdx = 0,
                        autoCompleteCountdown = null,
                        sessionState = localEngine.getSessionState()
                    )
                }
            } else {
                _uiStateFlow.update { it.copy(sessionState = localEngine.getSessionState()) }
            }
        }
        dropSummaryPrReads(sessionId)
        return RemoteDiscard.Discarded
    }

    /** Under telemetryLock, serialize session publication with attachment and weight delivery. */
    private fun activateSessionLocked(prepared: LocalWorkoutEngine.PreparedSession) {
        // An engage can carry a weight without telemetryLock. Serialize that send with
        // activation, including a first Free Lift log that preserves ordinary owed loads.
        synchronized(weightSendLock) {
            localEngine.activatePreparedSession(prepared)
            owedWeight?.takeIf { staleSessionWeightLocked(it.seq) }?.let {
                dropOwedWeightForAnotherLifterLocked(it)
            }
        }
        if (remoteStepLoad?.sessionChanged() == true) settleRemoteStepLoad(_telemetryFlow.value, live = false)
    }

    /**
     * Another client's `POST /api/sessions`. A workout start ([templateId]) or a session for a
     * lifter the kiosk doesn't show switches what it shows (its session and lifter), so it is
     * refused while the weight may be on ([loadBlockedNow], or a motor is expected and no fresh
     * frame reads it off: [motorFramesStale]): checked first, then again under
     * [telemetryLock] (where frames land and step changes apply) once the session has been saved.
     * The session and its lifter are made active only under that lock once the check passes
     * ([LocalWorkoutEngine.activatePreparedSession]), so a start refused there is never shown or
     * broadcast, even briefly: the new, empty session is just dropped. It is saved prepared and not
     * needing sync until then, so a sync push in that window can't export it and leave it behind,
     * and it is left out of History and the exports (listSessions) until marked, its first set or
     * finish, or dropped; one left by a run that stopped in between is resolved by the startup sweep
     * on the next app launch. A
     * session for the lifter shown with no template (a client's first Free Lift set) isn't gated
     * and goes ahead: it keeps that lifter, but it does become the active session, replacing one
     * already active. "Shown" means the lifter on screen only: a server session_state can show
     * another lifter than the engine's, and a session for the engine's lifter would switch the
     * screen back to them once the router refreshes, so it is gated like any other lifter. If the
     * lifter shown changes while an ungated session is created, it switches what is shown too, and
     * is treated as gated from the second check on. In the same locked step, a start that switches
     * what is shown ends the set shown ([resetSetRepsLocked]) and drops a weight a refusal left owed
     * ([bumpWeightIntent]); one that keeps the lifter shown only closes an open rep prompt.
     */
    suspend fun createSessionUnlessLoaded(userId: String, templateId: String?): RemoteStart {
        val shown = _uiStateFlow.value.activeUser?.id
        val gated = templateId != null || userId != shown
        if (gated) remoteChangeRefusal()?.let { return RemoteStart.Refused(it) }
        val prepared = localEngine.prepareSession(userId, templateId)
        afterWorkoutSessionCreatedForTest?.invoke()
        // The same lock and check as a step or workout change's (applyExerciseChange); taken with
        // no other lock held, and nothing suspends under it.
        val refusal = synchronized(telemetryLock) {
            // Decided once here, for both the check and what the start ends: an ungated start
            // switches what is shown too if the lifter shown changed while its session was made.
            val switches = gated || _uiStateFlow.value.activeUser?.id != shown
            val r = if (switches) remoteChangeRefusal() else null
            if (r == null) {
                activateSessionLocked(prepared)
                // The session a failed queued start left active is put away unadmitted.
                dropUnadmittedQueuedStartLocked()
                if (switches) {
                    // A workout start or another lifter's session replaces what is shown, in this
                    // step: the set shown ends (held reps dropped, an open rep prompt closed), and a
                    // weight a refusal left owed for it no longer goes out, as with the kiosk's Finish.
                    resetSetRepsLocked()
                    bumpWeightIntent()
                } else {
                    // A client's first Free Lift set for the lifter shown: the held reps are still
                    // that set's (its log ends them), but an open rep prompt no longer matches the
                    // session now active, so it closes.
                    dismissRepPromptLocked()
                }
            }
            r
        }
        if (refusal != null) {
            runCatching { localEngine.discardPreparedSession(prepared.session.id) }
            return RemoteStart.Refused(refusal)
        }
        // Already active and shown: a failed save leaves it so (the client is told it was created).
        // A failed mark leaves the session prepared until its first set or finish admits it.
        saveAfterPublish("Remote start not fully saved") { localEngine.persistActiveUser(prepared) }
        notifyDirtySync()
        return RemoteStart.Created(prepared.session)
    }

    /**
     * Runs [save], a local write that follows a change already published (a lifter switch or a
     * remote start), and logs its failure instead of throwing it: the change stays in effect and
     * its caller still finishes it. Cancellation is rethrown. Takes no lock.
     */
    private suspend fun saveAfterPublish(what: String, save: suspend () -> Unit) {
        try {
            save()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            runCatching { android.util.Log.w("SwonalRepo", "$what: ${t.message}", t) }
        }
    }

    /** Why another client's workout start or finish was refused: what the 409 tells it. */
    enum class RemoteRefusal {
        /** A frame reads the weight on. */
        WEIGHT_ON,
        /**
         * No frame reads it on, but none can vouch that it is off: an engage request no frame has
         * resolved yet, a motor is expected and no fresh frame came ([motorFramesStale]), or the
         * daemon reports its motor board link down while a motor is expected ([heldForBoardLink]).
         */
        WEIGHT_STATE_UNKNOWN,
    }

    /**
     * The refusal for another client's workout start or finish: [loadBlockedNow], a motor is
     * expected and no fresh frame reads the weight off ([motorFramesStale]), or the daemon reports
     * its motor board link down while a motor is expected ([heldForBoardLink]); null if none. The
     * reason is read in the same check, so it can't come from a later frame than the refusal.
     */
    private fun remoteChangeRefusal(): RemoteRefusal? = when {
        isWeightCurrentlyEngaged() -> RemoteRefusal.WEIGHT_ON
        loadBlockedNow() || heldForBoardLink() || motorFramesStale(monotonicNowMs()) ->
            RemoteRefusal.WEIGHT_STATE_UNKNOWN
        else -> null
    }

    /** What another client's workout start or session came to ([createSessionUnlessLoaded]). */
    sealed interface RemoteStart {
        /** It would switch what the kiosk shows while the weight may be on: nothing changed. */
        data class Refused(val reason: RemoteRefusal) : RemoteStart
        data class Created(val session: WorkoutSession) : RemoteStart
    }

    /** What another client's finish of a workout came to ([completeSessionUnlessLoaded]). */
    sealed interface RemoteFinish {
        /** The kiosk shows that workout and the weight may be on: nothing changed. */
        data class Refused(val reason: RemoteRefusal) : RemoteFinish
        /** No such session. */
        object NotFound : RemoteFinish
        data class Completed(val session: WorkoutSession) : RemoteFinish
    }

    /**
     * Another client's `POST /api/sessions/{id}/complete`. Finishing the workout the kiosk shows
     * changes what it shows (and its attachment), and a remote client never turns the weight off
     * for that, so it is refused while the weight may be on ([loadBlockedNow], a motor is expected
     * and no fresh frame reads it off: [motorFramesStale], or the daemon reports its motor board
     * link down while a motor is expected: [heldForBoardLink]). The check and the commit (the session
     * stops being the active one, in the engine and on screen) are one step under [telemetryLock],
     * where frames land and step changes apply. When the session was the shown one, its set ends in
     * that same step ([resetSetRepsLocked]: held reps dropped, an open rep prompt closed; and a weight
     * a refusal left owed no longer goes out: [bumpWeightIntent]), so a Log Set
     * tap that lands once the session is no longer active can't read the finished workout's reps and
     * save them into a new Free Lift session. The session is then completed outside the lock. If the
     * engine has no such session ([RemoteFinish.NotFound]), or the completion write throws, the session
     * is put back as active, with the exercise and rest timer the engine had for it (the error still
     * goes to the caller), unless another session has become active in the engine meanwhile (the
     * kiosk's copy is then left for the session mirror to bring the newer one, even if it has not yet), but the reps dropped stay dropped: holding them again would reopen that Log
     * Set race. It is not put back either once another finish went ahead after it took the session
     * (the kiosk's Finish: [finishEpoch], or another client's finish of this same session not
     * refused, such as a phone retrying this one: [remoteFinishSeqs]; a finish of another session
     * doesn't count), or once its row reads completed or deleted (read before the lock). A second finish of the
     * same session that found it already taken carries on what the first one took, so if both writes
     * fail the latest still puts the workout back. A Skip Rest (or any rest timer change) made
     * meanwhile is kept: the old timer does not come back. Once the completion is saved, a later step
     * failing leaves the workout finished. The completion write is not cancellable: once the session
     * has been taken, it is saved, or put back unless one of those exceptions holds. Another session
     * is finished as before and leaves the current set alone.
     */
    suspend fun completeSessionUnlessLoaded(sessionId: String): RemoteFinish {
        var mySeq = 0L
        // The workout this finish completes, held from before it stops being active (under
        // telemetryLock), as the kiosk's Finish does: History can't delete or edit it until the finish
        // ends, and a pull treats it as in progress until its completion commits.
        var finishHold: ActiveWorkoutGuard.Hold? = null
        var sessionHeld = false
        val refusal = synchronized(telemetryLock) {
            if (isShownSession(sessionId)) remoteChangeRefusal()?.let { return@synchronized it }
            var uiHad = false
            var engineTook: LocalWorkoutEngine.TakenSession? = null
            // Held, taken and (if nothing was taken) released in one step under the engine's state
            // lock, where a pull reads the workouts in progress: a pull never sees a hold this finish
            // drops. Nothing here suspends or waits for the database.
            localEngine.withSessionStateLocked {
                finishHold = localEngine.holdWorkout(sessionId)
                localEngine.holdSession(sessionId)
                sessionHeld = true
                afterRemoteFinishHoldForTest?.invoke()
                // Every finish of this session that goes ahead counts, even once it is no longer shown:
                // a second finish of it (a phone retrying) finds it already taken and must still stop
                // the first one's put-back. A finish of another session never does.
                mySeq = ++remoteFinishSeq
                val earlier = remoteFinishSeqs[sessionId]
                _uiStateFlow.update {
                    if (it.sessionState.activeSessionId != sessionId) return@update it
                    uiHad = true
                    it.copy(sessionState = it.sessionState.copy(activeSessionId = null))
                }
                engineTook = localEngine.takeActiveSessionIf(sessionId)
                // Found nothing to take because an earlier finish of it, still in progress, took it: carry
                // on what that one took (and its epoch), or both writes failing would leave the open
                // workout active nowhere. The earlier one no longer puts back.
                val owner = if (engineTook == null && !uiHad && earlier != null) {
                    RemoteFinishOwner(mySeq, earlier.engineTook, earlier.uiHad, earlier.epoch)
                } else {
                    RemoteFinishOwner(mySeq, engineTook, uiHad, finishEpoch)
                }
                remoteFinishSeqs[sessionId] = owner
                // Nothing active here was taken (a phone retrying a finish already done, or a workout
                // active nowhere): nothing to keep safe, so nothing is held. Held, a pull would keep this
                // kiosk's copy of it over a newer edit from another device and push that copy back.
                if (owner.engineTook == null && !owner.uiHad) {
                    finishHold?.release()
                    finishHold = null
                    localEngine.releaseSession(sessionId)
                    sessionHeld = false
                }
            }
            // The shown workout stops being the active one here, before the engine completes it, so
            // its completion hook will see it as not active and leave the set alone. Finishing it ends
            // its set, in this same step: a Log Set landing before the completion below must not find
            // no active session and the finished workout's reps still held (it would log them into a
            // new session). Only for what this finish took itself: an earlier one did that already.
            if (uiHad || engineTook != null) {
                resetSetRepsLocked()
                // Nor does a weight a refusal left owed for its step go out, as with the kiosk's Finish.
                bumpWeightIntent()
            }
            null
        }
        if (refusal != null) return RemoteFinish.Refused(refusal)
        afterRemoteFinishCommitForTest?.invoke()
        // Not completed: put it back where it was active, unless another has become active. The engine
        // gets its exercise and rest timer back too. The kiosk's copy follows what the engine holds
        // after that, in the same step under [telemetryLock] (engine stateLock inside it; neither
        // suspends): if another session became active in the engine and the session mirror has not
        // shown it yet, the kiosk's copy must not show this one over it, or a Log Set in that window
        // would log into this workout.
        // Nor is it put back once another finish went ahead since the take (the kiosk's Finish, or a
        // second client's finish of this session that may have saved it), or once its row reads
        // completed (a sync pull): the finished workout would come back as active and take sets.
        // Runs under [telemetryLock].
        // What it puts back is what its entry holds, which may be an earlier finish's take.
        fun putBackLocked(stillOpen: Boolean) {
            val mine = remoteFinishSeqs[sessionId]?.takeIf { it.seq == mySeq } ?: return
            if (finishEpoch != mine.epoch || !stillOpen) return
            mine.engineTook?.let { localEngine.restoreActiveSession(it) }
            if (!mine.uiHad) return
            beforePutBackUiForTest?.invoke()
            // Decided and written under the engine's state lock, which every session activation takes
            // (a Free Lift first set's new session and a server session_state activate without
            // telemetryLock): one that lands before this sees its session here, and one that lands
            // after publishes it after this write, so the mirror then brings it over whatever this
            // put back.
            localEngine.withSessionStateLocked { engineNow ->
                val active = engineNow.activeSessionId
                // Another session is active in the engine: the mirror brings it, never show this one over it.
                if (active != null && active != sessionId) return@withSessionStateLocked
                insidePutBackLockedForTest?.invoke()
                _uiStateFlow.update {
                    when {
                        it.sessionState.activeSessionId != null -> it
                        // The engine has it back: take its state, exercise and rest timer included.
                        active == sessionId -> it.copy(sessionState = engineNow)
                        // Only the kiosk's copy had it (the engine had none active): put back the id alone.
                        else -> it.copy(sessionState = it.sessionState.copy(activeSessionId = sessionId))
                    }
                }
            }
        }
        suspend fun putBack() {
            beforePutBackForTest?.invoke()
            // Read before taking the lock: no DB I/O under a monitor. Not cancellable, like the write.
            // A failed read keeps the put-back (the row is taken as still open). A deleted workout is
            // not open: completing it found nothing (NotFound), and it must not come back as active.
            val stillOpen = withContext(NonCancellable) {
                runCatching { localDb.isSessionOpen(sessionId) }.getOrDefault(true)
            }
            synchronized(telemetryLock) { putBackLocked(stillOpen) }
        }
        var saved = false
        try {
            val completed = try {
                // Not cancellable: the session has been taken, so the write must run to its end, saved
                // or failed. A cancellation could otherwise land before the commit (waiting for the DB
                // mutex, or entering its IO context) and leave no active workout with the row
                // unfinished, or after the commit but before [onSaved], where putting the session back
                // would be wrong.
                withContext(NonCancellable) {
                    // Once it commits, no hold makes it in progress for a pull any more, this one's
                    // or another finish's of it (LocalWorkoutEngine.completeSession). History's hold
                    // stays until the finish ends.
                    localEngine.completeSession(sessionId, onSaved = {
                        saved = true
                        // Saved: no finish of this session puts it back now, even one that carries on
                        // this one's take and read the row as still open before this write.
                        synchronized(telemetryLock) { remoteFinishSeqs.remove(sessionId) }
                    })
                }
            } catch (e: Throwable) {
                if (!saved) putBack()
                throw e
            }
            if (completed == null) {
                putBack()
                return RemoteFinish.NotFound
            }
            return RemoteFinish.Completed(completed)
        } finally {
            // Done with this session: its entry goes, unless a later finish of it holds it now.
            synchronized(telemetryLock) { if (remoteFinishSeqs[sessionId]?.seq == mySeq) remoteFinishSeqs.remove(sessionId) }
            if (sessionHeld) localEngine.releaseSession(sessionId)
            finishHold?.release()
        }
    }

    /**
     * Unit tests only: runs in a failed [completeSessionUnlessLoaded]'s put-back after the engine's
     * restore, before the kiosk's copy is decided (under telemetryLock, not the engine's state lock).
     */
    @Volatile
    internal var beforePutBackUiForTest: (() -> Unit)? = null

    /**
     * Unit tests only: runs in a failed [completeSessionUnlessLoaded]'s put-back after the engine's
     * session state has been read and this session kept, right before the kiosk's copy is written.
     * Runs under telemetryLock AND the engine's state lock, so a session activation on another
     * thread waits until the put-back's UI write is done.
     */
    @Volatile
    internal var insidePutBackLockedForTest: (() -> Unit)? = null

    /** Unit tests only: runs at the start of a failed [completeSessionUnlessLoaded]'s put-back, before any lock. */
    @Volatile
    internal var beforePutBackForTest: (suspend () -> Unit)? = null

    /**
     * Unit tests only: runs in [completeSessionUnlessLoaded] right after it holds the workout, before
     * it takes it (under telemetryLock and the engine's state lock).
     */
    @Volatile
    internal var afterRemoteFinishHoldForTest: (() -> Unit)? = null

    /** Unit tests only: runs in [completeSessionUnlessLoaded] after its commit, before the engine completes the session. */
    @Volatile
    internal var afterRemoteFinishCommitForTest: (suspend () -> Unit)? = null

    /**
     * Whether [sessionId] is the workout session the kiosk shows: the UI's, or the engine's active
     * one (a server session_state broadcast can overwrite the UI's with the server's own value).
     */
    fun isShownSession(sessionId: String): Boolean =
        sessionId == _uiStateFlow.value.sessionState.activeSessionId ||
            sessionId == localEngine.getSessionState().activeSessionId

    /**
     * [expectedStep], [expectedSessionId]: the routine step and session a set-log finish was decided
     * from. If the lifter has stepped by hand or left the routine since, or a newer session has
     * started (a routine start creates its session before publishing the routine), the finish is
     * dropped.
     */
    private suspend fun finishWorkoutInternal(expectedStep: KioskUiState? = null, expectedSessionId: String? = null) {
        // Leave the routine first, then complete its session. Checking the expected step, reading
        // the session and leaving the routine are one unit under telemetryLock (shared with step,
        // exercise and workout changes, the set-log advance and a lifter switch's commit), so a step
        // or routine start either lands before (and a set-log finish is dropped) or after (and
        // stands): completing the old session below can no longer clear it. The free-lift
        // attachment resolves for the lifter active at that moment.
        var sessionId: String? = null
        // The workout this finish completes, held from when it is chosen (still active, under
        // telemetryLock) until its completion is written: History can't delete it in between.
        var finishHold: ActiveWorkoutGuard.Hold? = null
        val left = synchronized(telemetryLock) {
            val cur = _uiStateFlow.value
            if (expectedStep != null) {
                if (!cur.isSameRoutineStepAs(expectedStep)) return@synchronized false
                if (localEngine.getSessionState().activeSessionId != expectedSessionId) return@synchronized false
            }
            // Turning the weight off below would otherwise start a countdown (or, with the timer
            // Off, the release auto-log) for reps left on the counter and log them into a new
            // session. Both are held off until the routine is cleared and the reps left on the
            // counter are handed to the finished workout (below), so only a new rep arms the countdown.
            finishHolds++
            // A remote finish's put-back now yields to this one, of whichever session ([completeSessionUnlessLoaded]).
            finishEpoch++
            sessionId = expectedSessionId ?: cur.sessionState.activeSessionId
            finishHold = localEngine.holdWorkout(sessionId)
            val wasInRoutine = cur.routineSteps.isNotEmpty()
            // What the step shown had (a pick made on it included), to tell whether leaving changes it.
            val shownAttachment = cur.activeExercise?.let { attachmentOwedFor(it, cur) }
            lastAutoLoggedStepKey = null
            loggedAwaitingAdvance = null
            pendingAttachmentResend = null
            lifterAttachmentPick = null
            // Nor is a weight a refusal left owed for the workout's step (owedWeight).
            bumpWeightIntent()
            // The engine's state too (the UI mirrors it), so nothing puts this session back as active.
            // Held first, until completed below: a pull in between treats it as in progress.
            sessionId?.let { localEngine.holdSession(it); localEngine.clearActiveSessionIf(it) }
            _uiStateFlow.update {
                it.copy(
                    activeTemplateName = null,
                    routineSteps = emptyList(),
                    currentStepIdx = 0,
                    freeLiftSide = FreeLiftSide(),
                    sessionState = it.sessionState.copy(activeSessionId = null, restTimerEndsAt = null)
                )
            }
            // Back to a free lift: drop the last routine item's pick (e.g. BAR) for the exercise's own.
            // Finishing a free-lift session keeps whatever attachment the lifter chose. The gate holds
            // it until resistance (disabled just below) is confirmed off.
            val freeLiftAttachment = if (wasInRoutine) {
                _uiStateFlow.value.let { ui -> ui.activeExercise?.let { ui.accessoryFor(it) } }
            } else {
                null
            }
            freeLiftAttachment?.let { applyMotorAccessory(it) }
            // Out of the workout: no attachment is owed for it any more, unless leaving the routine
            // changes it. That one is owed until it lands, so it is declared, like a change's.
            declareAccessory(freeLiftAttachment?.takeUnless { it.equals(shownAttachment, ignoreCase = true) })
            true
        }
        if (!left) {
            finishHold?.release()
            return
        }
        cancelAutoComplete()
        val completed = try {
            // Its summary takes the PR read its completion (below) starts.
            sessionId?.let { awaitSummaryPrRead(it) }
            disableWeight()
            skipRestTimer()
            // keepLive: the engine already stopped calling it active (above), so a pull may have
            // deleted it since; finishing brings it back in the same transaction, unless another
            // finish (a phone's) completed it first (see SwonalDatabase.markSessionCompleted).
            sessionId?.let { id ->
                beforeFinishCompletionForTest?.invoke()
                runCatching { localEngine.completeSession(id, keepLive = true) }.getOrNull()
            }
        } finally {
            finishHold?.release()
            // The routine is cleared now, so a later weight-off frame has no step to auto-log.
            synchronized(telemetryLock) {
                autoCompleteTimer.discardReps()
                autoCompleteFired = null
                autoCompleteTickSec = 0
                finishHolds--
            }
            sessionId?.let { localEngine.releaseSession(it) }
            _uiStateFlow.update { it.copy(autoCompleteCountdown = null) }
        }
        resetSetReps()
        // Its completion failed: the session left is put away. A started queued workout whose own
        // admission failed on it no longer waits for that session's admission (it stays queued).
        if (completed == null) sessionId?.let { id ->
            synchronized(telemetryLock) { dropUnadmittedQueuedStartLocked(id) }
            // No summary for it: no PR read is kept for it.
            dropSummaryPrReads(id)
        }
        if (completed != null) {
            _uiStateFlow.value.activeUser?.id?.let { uid ->
                runCatching { localEngine.listSessions(uid) }.onSuccess { sessions ->
                    if (_uiStateFlow.value.activeUser?.id == uid) {
                        _uiStateFlow.update { it.copy(recentSessions = sessions) }
                    }
                }
            }
            // Its PRs: those of the sets its completion saved.
            beforeSummaryPrReadForTest?.invoke(completed)
            _effectsFlow.tryEmit(KioskEffect.ShowWorkoutSummary.forOwner(completed, completedWorkoutPrHits(completed)))
        }
        afterFinishWorkoutForTest?.invoke()
    }

    /** Unit tests only: runs in [finishWorkoutInternal] after it took the workout, before it completes it. */
    @Volatile
    internal var beforeFinishCompletionForTest: (suspend () -> Unit)? = null

    /** Unit tests only: runs at the end of a finish that went ahead ([finishWorkoutInternal]). */
    @Volatile
    internal var afterFinishWorkoutForTest: (() -> Unit)? = null

    /** Unit tests only: runs just before a finish takes its summary's PRs ([completedWorkoutPrHits]). */
    @Volatile
    internal var beforeSummaryPrReadForTest: (suspend (completed: WorkoutSession) -> Unit)? = null

    @Synchronized
    fun addRestSeconds(extraSec: Int) {
        if (_uiStateFlow.value.authRequired) return
        if (frozenRest>0) {
            frozenRest=(frozenRest+extraSec).coerceIn(1,3600)
            return
        }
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

    @Synchronized
    fun skipRestTimer() {
        if (_uiStateFlow.value.authRequired) return
        frozenRest=0
        restOwner=null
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

    fun completeSpotifySpeakerAuth(
        codeOrUrl: String,
        userId: String? = null,
        onDone: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val uid = userId?.takeIf { it.isNotBlank() } ?: _uiStateFlow.value.activeUser?.id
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

    /**
     * PR 13: a set logged outside the kiosk's own Complete Set path (the companion, through the
     * embedded API) gets the same celebration or "First time!" note. The kiosk's own path does this
     * in its set logging, so each set celebrates once. [kioskLocked] is the lock state from before
     * the caller refreshed app state (a refresh clears it): a locked kiosk shows and announces
     * nothing. A workout's summary reads its PRs from the PR log, so a locked kiosk's PR is in it
     * too. MainActivity checks the lock again where the effect is shown.
     */
    suspend fun logSetFromCompanion(log: suspend () -> SetLogResponse): SetLogResponse =
        logSetFromCompanion({ _uiStateFlow.value.authRequired }, log)

    /**
     * A set logged by the companion (embedded API): runs [log], refreshes app state, then
     * [noteSetLoggedElsewhere]. The kiosk counts as locked if [kioskLocked] is true before the set
     * is logged or right after it (a lock that engaged during the write). Both reads come before
     * refreshAppState(), which clears the flag. The set's awards are checked only if [log] saved it
     * through [logRemoteSet], which marks it as the newest set ([AwardCelebrations.noteSetSaved]).
     */
    internal suspend fun logSetFromCompanion(
        kioskLocked: () -> Boolean,
        log: suspend () -> SetLogResponse
    ): SetLogResponse {
        val lockedBefore = kioskLocked()
        val res = log()
        val locked = lockedBefore || kioskLocked()
        refreshAppState()
        noteSetLoggedElsewhere(res, locked)
        return res
    }

    /**
     * The celebration for a set another client logged ([logSetFromCompanion]; the embedded API's set
     * route): its PR or "First time!" note and the awards it earned ([awardCelebrations]). Only for a
     * set of the active workout by a known lifter of an exercise whose name is known, and nothing while
     * [kioskLocked]. Its awards are checked only while it is still the newest set saved ([logRemoteSet]
     * marks it): a kiosk set saved since keeps its own award check, and its card shows only if no set
     * saved since has shown anything ([AwardCelebrations.emitForSavedSet]).
     */
    fun noteSetLoggedElsewhere(resp: SetLogResponse, kioskLocked: Boolean) {
        // Nothing while locked. Otherwise any set can earn an award (awardCelebrations, below), not only
        // a PR or a first time.
        if (kioskLocked) return
        val ui = _uiStateFlow.value
        val set = resp.setLog
        // A set added to an older workout isn't "just lifted": no overlay mid-way through today's.
        if (set.sessionId != ui.sessionState.activeSessionId) return
        val lifter = ui.users.firstOrNull { it.id == set.userId } ?: return
        val exercise = ui.exercises.firstOrNull { it.id == set.exerciseId }
        val exerciseName = exercise?.name ?: set.exercise?.name ?: return
        val accessory = exercise?.accessory ?: set.exercise?.accessory
        val prEvent = awardCelebrations.emitForSavedSet(
            celebrationFor(ui, lifter, set.exerciseId, exerciseName, accessory, set.weightLb, set.repsCompleted, resp),
            set.id
        )
        // After the PR's emit, so an award line can only ever follow it.
        awardCelebrations.afterSetLogged(AwardCelebrations.SetToCheck.of(ui, lifter, set.sessionId, set.id, prEvent))
    }

    /** PR 13: what to show for a logged set, judged by the PR log (null: an ordinary set). */
    private fun celebrationFor(
        ui: KioskUiState,
        lifter: User,
        exerciseId: String,
        exerciseName: String,
        accessory: String?,
        weightLb: Double,
        reps: Int,
        resp: SetLogResponse
    ): PrCelebration.Event? {
        return PrCelebration.eventFor(
            PrCelebration.LoggedSet(
                exerciseName = exerciseName,
                bodyweight = PrCelebration.isBodyweight(accessory),
                weightLb = weightLb,
                reps = reps,
                unit = lifter.weightUnit,
                newPr = resp.newPr,
                firstTime = resp.firstTime,
                previousBestWeightLb = resp.previousBestWeightLb,
                previousBestReps = resp.previousBestReps,
                lifterName = celebratedLifterName(ui, lifter),
                accentHex = lifter.accentColor,
                barTotal = BarWeight.isBarMove(exerciseId, ui.exercises)
            )
        )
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

    /** Guards [coachRequestSeq] and every coach reply written to the UI state. */
    private val coachReplyLock = Any()

    /**
     * Bumped by every [askCoach] that answers, under [coachReplyLock] together with what it writes
     * (the weight off's reply, a prompt's loading state), so an answer that comes back after a newer
     * [askCoach] (a weight off included) is dropped instead of replacing that one's reply or loading state.
     */
    private var coachRequestSeq = 0L
    /** The lifter the newest [askCoach] request ([coachRequestSeq]) asks for, under [coachReplyLock]. */
    private var coachRequestUserId: String? = null

    /**
     * The lifter the last [askCoach] answer shown was for, under [coachReplyLock] (null: none shown
     * yet, or a weight off's reply with no lifter active): a suggestion only they can apply. Kept when another lifter takes over ([dropCoachAnswer]),
     * so a tap on the previous lifter's button still finds it theirs.
     */
    private var coachAnswerUserId: String? = null

    /**
     * The weights a coach load may ask for: the daemon's range ([KioskUiState.weightLimits]). A mode no longer
     * lowers its top ([Units.clampWeightForDynamicMode] keeps the base; the mode's extra is trimmed instead), so a
     * suggestion reads as the weight a tap sends.
     */
    fun coachWeightLimits(): WeightLimits {
        val limits = _uiStateFlow.value.weightLimits
        val frame = _telemetryFlow.value
        val effMod = Units.effectiveModifierPct(frame.profileMode, frame.modifierPct)
        return limits.copy(maxLb = Units.clampWeightForDynamicMode(limits.maxLb, frame.profileMode, effMod, limits))
    }

    /**
     * Drops the coach's answer and any still on its way when [userId] takes over, unless it is
     * theirs: the engine can show the new lifter before the switch gets here, and a question they
     * asked meanwhile is kept.
     */
    private fun dropCoachAnswer(userId: String) {
        synchronized(coachReplyLock) {
            val askedByThem = coachRequestUserId == userId
            val answerIsTheirs = coachAnswerUserId == userId
            if (!askedByThem) coachRequestSeq++
            _uiStateFlow.update {
                it.copy(
                    coachLoading = askedByThem && it.coachLoading,
                    coachReply = it.coachReply.takeIf { answerIsTheirs },
                    coachAction = it.coachAction.takeIf { answerIsTheirs }
                )
            }
        }
    }

    /**
     * Clears the coach's answer from the screen if it was for a lifter other than the one active now (a
     * Work-In rotation, a routine started for them, a Companion or server change made them active).
     * Only the answer shown: a question the new lifter has already asked is theirs, and keeps going (an
     * answer still on its way for the previous one is dropped as it comes back: [publishCoachAnswer]).
     */
    private fun clearCoachAnswerOfAnotherLifter() {
        synchronized(coachReplyLock) {
            val answeredFor = coachAnswerUserId ?: return
            if (answeredFor == _uiStateFlow.value.activeUser?.id) return
            _uiStateFlow.update { it.copy(coachReply = null, coachAction = null) }
        }
    }

    /** Unit tests only: runs once an [askCoach] answer from the coach has been applied or dropped. */
    @Volatile
    internal var afterCoachAnswerForTest: (() -> Unit)? = null

    /**
     * Sends [prompt] to the coach. A prompt that asks for the weight off anywhere in it
     * ([LocalAiCoachEngine.isDisengageCommand]) is not sent to it: it turns the weight off at once, as
     * the dial's WEIGHT OFF does, even while the kiosk is locked or no lifter is active ([disableWeight]
     * is always allowed), and the kiosk says it was requested ([COACH_WEIGHT_OFF_REPLY]); a coach answer
     * still on its way is dropped. Any other prompt, "weight on" included, goes to the coach, which
     * never engages the motor: what it suggests ([sanitizeCoachAction], in the lifter's unit) waits for
     * a tap ([executeCoachAction]). Such a prompt is ignored while the kiosk is locked or no lifter is
     * active.
     */
    fun askCoach(prompt: String) {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return
        if (LocalAiCoachEngine.isDisengageCommand(trimmed)) {
            // First, outside the lock: nothing may delay WEIGHT OFF.
            disableWeight()
            synchronized(coachReplyLock) {
                coachRequestSeq++
                // The reply shown is now the lifter's on screen (none: no one's), so a switch to another
                // lifter clears it ([dropCoachAnswer]) rather than finding an older answer of theirs.
                coachAnswerUserId = _uiStateFlow.value.activeUser?.id
                _uiStateFlow.update {
                    it.copy(coachLoading = false, coachReply = COACH_WEIGHT_OFF_REPLY, coachAction = null)
                }
            }
            // Also as a message: a repeat leaves the state unchanged, and the coach reply isn't always shown.
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(COACH_WEIGHT_OFF_REPLY))
            return
        }
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        val uid = ui.activeUser?.id ?: return
        val telemetry = _telemetryFlow.value
        val vbt = _vbtFlow.value
        val limits = coachWeightLimits()
        val request = synchronized(coachReplyLock) {
            _uiStateFlow.update { it.copy(coachLoading = true) }
            coachRequestUserId = uid
            ++coachRequestSeq
        }
        scope.launch {
            runCatching {
                localAiCoach.ask(
                    userId = uid,
                    prompt = trimmed,
                    exerciseName = ui.activeExercise?.name,
                    currentWeightLb = telemetry.targetWeightLb,
                    repCount = telemetry.repCount,
                    meanVelocity = vbt.currentVelocityCmSec,
                    velocityDropPct = vbt.velocityDropPct,
                    weightLimits = limits,
                    barTotal = ui.activeBarMove
                )
            }.onSuccess { resp ->
                publishCoachAnswer(
                    request, uid, resp.reply,
                    sanitizeCoachAction(resp.suggestedAction, ui.activeUnit, limits, barTotal = ui.activeBarMove)
                )
            }.onFailure { err ->
                publishCoachAnswer(request, uid, "Coach unavailable: ${err.message}", null)
            }
            afterCoachAnswerForTest?.invoke()
        }
    }

    /**
     * Shows [request]'s answer to [userId], unless a newer [askCoach] has answered or started since, or
     * another lifter has taken over (then it only stops loading).
     */
    private fun publishCoachAnswer(request: Long, userId: String, reply: String, action: CoachSuggestedAction?) {
        synchronized(coachReplyLock) {
            if (coachRequestSeq != request) return
            if (_uiStateFlow.value.activeUser?.id != userId) {
                _uiStateFlow.update { it.copy(coachLoading = false) }
                return
            }
            coachAnswerUserId = userId
            val owned = action?.copy(answeredForUserId = userId)
            _uiStateFlow.update { it.copy(coachLoading = false, coachReply = reply, coachAction = owned) }
        }
    }

    /**
     * Applies [action], the coach suggestion the lifter tapped: a weight step or weight target (refused
     * while the weight is on, like every load the kiosk sends for the lifter off the dial, and told
     * [coachWeightOnMessage]; a refused suggestion stays, to tap once the weight reads off) or a rest skip. Then clears the suggestion from
     * the screen, unless a different answer has already replaced it there (an equal one is cleared:
     * the screen may never have shown the newer instance). Callers pass the action their button
     * showed, not the state's current one, so a tap never applies an answer it didn't show.
     *
     * Applies nothing, and clears the suggestion, if it was another lifter's (one took over since), or
     * if its load is no longer one the dial can send as shown ([coachWeightLimits]: the daemon's
     * range, the mode or the modifier changed since). A load no link carried to an expected motor
     * keeps it, and the load shown; so does a target while the motor reports its board link down (a
     * step is held for the link instead, as before, but only one scoped to the engine's lifter:
     * another lifter taking over drops it. A step for a lifter only a server shows over the engine's
     * isn't held: it keeps its button, as a target does). A load that did go out for the engine's
     * lifter, and that the daemon then refused (say for a lost link), is owed for them like any step's
     * load ([oweRefusedWeight]), and a lifter change drops it; one for a lifter only a server shows is
     * owed unscoped, as before. A step whose dial weight changed between the tap's read and the send's
     * [telemetryLock] (a frame, or a lifter switch's load, both set under that lock) sends nothing and keeps its
     * button ([COACH_STEP_DIAL_MOVED]), once the lifter checks have passed.
     */
    fun executeCoachAction(action: CoachSuggestedAction) {
        val ui = _uiStateFlow.value
        if (ui.authRequired) return
        // The lifter the tapped suggestion itself answered (a button can still show the previous
        // lifter's after a newer answer for the next one); an action built elsewhere has none.
        val answeredFor = action.answeredForUserId ?: synchronized(coachReplyLock) { coachAnswerUserId }
        if (answeredFor != null && answeredFor != ui.activeUser?.id) {
            clearCoachAction(action)
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(COACH_ACTION_OTHER_LIFTER))
            return
        }
        val safe = sanitizeCoachAction(action, ui.activeUnit, ui.weightLimits, barTotal = action.barTotal)
        when (safe?.type) {
            "set_weight_delta", "set_weight_target" -> {
                if (action.barTotal != ui.activeBarMove) {
                    // Its label showed bar totals and the move no longer is a bar move, or the other way: the
                    // tap would load twice or half what the button said. Nothing is sent.
                    clearCoachAction(action)
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(COACH_ACTION_MOVE_CHANGED))
                    return
                }
                if (isWeightCurrentlyEngaged()) {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(coachWeightOnMessage()))
                    return
                }
                // sanitizeCoachAction keeps a step only with its deltaLb and a target only with a finite
                // weightLb. The load the tap sends, exactly, or nothing: a target's as its button offered it
                // when shown ([CoachSuggestedAction.offeredLb]; one built without it, as its weightLb), not
                // worked out again in the range now, so a range that changed since (the daemon's, or the
                // mode's) is caught below, not sent silently (a 60.3 LB top that grows to 60.5 would turn it
                // into 60.5); a step's as the dial sends it now ([coachDialLoad]), only if the step itself
                // stays inside the range. Anything else is the range or the mode changing it, so the tap
                // would send a load it didn't show.
                // On a bar move (the action's, checked equal to the move's above) the bar's per-arm range.
                val limitsNow = BarWeight.perArmLimits(coachWeightLimits(), action.barTotal)
                // A step from the dial as read here; refused under the lock below if a frame or a lifter switch
                // (each sets the dial under that lock) moved it in between, so "+5 LB" isn't sent from a weight
                // they replaced. A load another path puts on the dial without that lock (a Companion's, a routine
                // step's) can still land between the check and the send, as it can for any send.
                val stepFromLb = _telemetryFlow.value.targetWeightLb
                val stepTo = if (safe.type == "set_weight_delta") stepFromLb + (safe.deltaLb ?: 0.0) else null
                val loadLb = if (stepTo == null) action.offeredLb ?: action.weightLb ?: return else coachDialLoad(stepTo, limitsNow)
                val refuseCutDown = {
                    clearCoachAction(action)
                    _effectsFlow.tryEmit(
                        KioskEffect.ShowMessage(
                            "The dial allows ${coachWeightLimits().let {
                                if (action.barTotal) it.barTotalRangeLabel(ui.activeUnit) else it.rangeLabel(ui.activeUnit)
                            }} now. Ask the Coach again."
                        )
                    )
                }
                if (!limitsNow.contains(loadLb) || (stepTo != null && !limitsNow.contains(stepTo))) {
                    refuseCutDown()
                    return
                }
                // Checked again against the command itself (it carries its own mode and modifier), so
                // a mode change since the check above can't cut it down either. A target isn't held
                // while the motor reports its board link down (once sent, a daemon refusal owes it like
                // a step's load, for the engine's lifter alone, below); a step is, as before, but only one scoped
                // to the engine's lifter (a step for a lifter only a server shows isn't: nothing could
                // drop it for the next one). Whatever the send leaves owed is that lifter's alone, as a
                // Work-In partner's weight is ([sendLifterWeight]): the check, the send and the
                // registration are one step under [telemetryLock], which [switchUser] holds while it ends
                // the old lifter's intent, so a step held for the link, or a load the daemon refuses,
                // never goes out for the next lifter picked on this kiosk. (A lifter another client picks
                // in server sync changes only the screen, and ends no intent: a Work-In partner's weight
                // is the same.)
                // The lifter shown may be a server's (another client picked them) over the engine's
                // ([serverLifterOverlay]): their own load goes out, unscoped, as before; the engine
                // moving on without such a server state (a Work-In rotation) refuses it. The overlay must
                // name the lifter who tapped (not only match the state shown, whose lifter may be a
                // fallback), and still sit on the engine's state as it is: any engine change replaces
                // that instance. Matched by lifter, not by the state shown's instance, which a queued
                // workout copies.
                beforeCoachLoadLockForTest?.invoke()
                var dialMoved = false
                var moveChanged = false
                val send = synchronized(telemetryLock) {
                    val engine = localEngine.getSessionState()
                    val lifter = engine.activeUserId.takeIf { it.isNotBlank() }.orEmpty()
                    if (answeredFor != null) {
                        val shown = _uiStateFlow.value
                        if (shown.activeUser?.id != answeredFor) return@synchronized null
                        if (lifter.isNotBlank() && lifter != answeredFor &&
                            serverLifterOverlay?.let { (overlay, underlying) ->
                                overlay.activeUserId == answeredFor && underlying === engine
                            } != true
                        ) return@synchronized null
                    }
                    // Checked again here: a step or exercise change publishes its move under this lock, and one that
                    // landed since the check above would get a load worked out for the other kind of move (a bar
                    // total's half on a handle move, or a handle load on a bar move). Before the dial check: such a
                    // change usually moves the dial too, and the suggestion is cleared, not kept to retry.
                    if (action.barTotal != _uiStateFlow.value.activeBarMove) {
                        moveChanged = true
                        return@synchronized null
                    }
                    // After the lifter checks: a switch moves the dial too, and its tap was for another lifter.
                    if (stepTo != null && _telemetryFlow.value.targetWeightLb != stepFromLb) {
                        dialMoved = true
                        return@synchronized null
                    }
                    val scopeTo = lifter.takeIf { it.isNotBlank() && (answeredFor == null || answeredFor == it) }
                    // The dial and asked-% record as they were, put back below, still under the lock, if no link took the load.
                    val snapshot = snapshotOptimisticDialLocked()
                    setWeightTracked(
                        loadLb, null, null,
                        allowWhileEngaged = false,
                        owedIfLinkLost = safe.type == "set_weight_delta" && scopeTo != null,
                        byLifter = false,
                        refuseIfCutDown = true
                    ).let { s ->
                        val seq = s.seq
                        if (scopeTo != null && s.result != MotorSend.REFUSED && seq != null) {
                            registerLifterWeightIntent(scopeTo, seq, null)
                        }
                        // Sent or owed: until the motor has it, a press would start the set at the load before it.
                        if (s.result != MotorSend.REFUSED && seq != null) {
                            holdButtonForKioskWeightLocked(activeLifterKey(), seq)
                        }
                        // Shown, but no link took it while a motor is expected: the dial goes back to what it
                        // showed before the tap (here, below, still under the lock) and the button stays. Read
                        // once, here, so that and the takeover agree.
                        val putBack = s.result == MotorSend.NO_LINK && seq == null && !s.notOwedForBoardLink &&
                            motorLinkExpected()
                        // The lifter's own change (setWeight's byLifter) only once the tap took effect: sent,
                        // owed, or set on the dial with no motor expected. A tap that left the dial and its
                        // button as they were doesn't take over from a switch's or the launch's load. Still
                        // under telemetryLock, where those check it before they send.
                        val tookEffect = s.result == MotorSend.SENT || seq != null ||
                            (s.result == MotorSend.NO_LINK && !s.notOwedForBoardLink && !putBack)
                        if (tookEffect) {
                            noteLifterTookOverLaunchRestore()
                            noteLifterWeightChange()
                        }
                        // Put back before the lock is let go: a load another path puts on the dial under it
                        // (a switch's remembered load) comes after, and stays.
                        if (putBack) {
                            restoreOptimisticDialLocked(snapshot, s)
                        }
                        s to putBack
                    }
                }
                afterCoachLoadSendForTest?.invoke()
                if (moveChanged) {
                    clearCoachAction(action)
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(COACH_ACTION_MOVE_CHANGED))
                    return
                }
                if (dialMoved) {
                    // Nothing sent; the button stays, and a tap now steps from the dial as it is.
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(COACH_STEP_DIAL_MOVED))
                    return
                }
                if (send == null) {
                    clearCoachAction(action)
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(COACH_ACTION_OTHER_LIFTER))
                    return
                }
                val (sent, putBack) = send
                if (sent.cutDown) {
                    refuseCutDown()
                    return
                }
                // Refused anyway (the weight engaged or the kiosk locked since the check above, or an
                // experimental mode is off, which shows its own message): keep it.
                if (sent.result == MotorSend.REFUSED) {
                    if (isWeightCurrentlyEngaged()) {
                        _effectsFlow.tryEmit(KioskEffect.ShowMessage(coachWeightOnMessage()))
                    }
                    return
                }
                // A load not owed for the board link (nothing was shown or sent), or a load no link took
                // while a motor is expected (shown, not sent: the dial was put back above, under the lock).
                // Either way it never left the kiosk: keep the button to retry.
                if (sent.notOwedForBoardLink) {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(MOTOR_UNREACHABLE_NOT_CHANGED))
                    return
                }
                if (putBack) {
                    _effectsFlow.tryEmit(KioskEffect.ShowMessage(MOTOR_UNREACHABLE_NOT_CHANGED))
                    return
                }
            }
            "skip_rest" -> skipRestTimer()
        }
        clearCoachAction(action)
    }

    /**
     * What a coach load refused because the weight reads on tells the lifter: to turn it off first,
     * or, while the motor software isn't answering ([isMotorSoftwareUnreachable]: the "on" is the
     * last frame, and turning it off can't be confirmed), that the motor can't be reached, as a step
     * change says ([changeRefusedMessage]).
     */
    private fun coachWeightOnMessage(): String =
        if (isMotorSoftwareUnreachable()) MOTOR_UNREACHABLE_NOT_CHANGED else COACH_LOAD_WEIGHT_ON

    /**
     * Clears [action] from the screen, unless a different answer has already replaced it there (an
     * equal one is cleared: the screen may never have shown the newer instance).
     */
    private fun clearCoachAction(action: CoachSuggestedAction) {
        _uiStateFlow.update { if (it.coachAction == action) it.copy(coachAction = null) else it }
    }

    /**
     * Stores the AI coach settings and publishes them to [KioskUiState.coachConfig] at once, so the
     * coach bar and the Workout Screen card's coach row follow a save without waiting for a refresh.
     * Every place that saves them (Settings, the embedded API, [saveCoachConfig]) goes through here.
     */
    suspend fun updateCoachConfig(
        provider: String? = null,
        model: String? = null,
        apiKey: String? = null,
        baseUrl: String? = null,
        clearApiKey: Boolean = false
    ): CoachConfig {
        val cfg = localAiCoach.setConfig(provider = provider, model = model, apiKey = apiKey, baseUrl = baseUrl, clearApiKey = clearApiKey)
        _uiStateFlow.update { it.copy(coachConfig = cfg) }
        return cfg
    }

    /**
     * Saves the AI Coach settings from Settings ([updateCoachConfig], which shows them) and queues them
     * for sync. Throws, saving nothing, while the kiosk is locked.
     */
    suspend fun saveCoachConfig(provider: String, model: String, apiKey: String?, baseUrl: String?): CoachConfig {
        check(!_uiStateFlow.value.authRequired) { "Unlock the kiosk to change AI Coach settings" }
        // Not cancelled with the dialog that asked (it closes when the weight engages): a saved config
        // always reaches the screen.
        return withContext(NonCancellable) {
            updateCoachConfig(provider = provider, model = model, apiKey = apiKey, baseUrl = baseUrl)
                .also { notifyDirtySync() }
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

    /**
     * Whether the Swonal daemon is installed on this Tonal (the boot hook's read-only probe, one bounded
     * root call). [com.swonal.kiosk.receiver.DaemonPresence.UNKNOWN] when root failed or timed out.
     */
    suspend fun probeDaemonInstall(): com.swonal.kiosk.receiver.DaemonPresence = withContext(Dispatchers.IO) {
        runCatching {
            StockHandoffFallback.probeDaemonInstall { com.swonal.kiosk.util.BoundedShell.su(it, StockHandoffFallback.ROOT_TIMEOUT_MS) }
        }.getOrDefault(com.swonal.kiosk.receiver.DaemonPresence.UNKNOWN)
    }

    suspend fun switchToStockMode(): Boolean {
        if (_uiStateFlow.value.authRequired) return false
        if (stockHandoffBlockedByBoot()) return false
        if (AppUpdateManager.daemonHandoffInProgress.get() || AppUpdateManager.pendingInstallRecoveryRunning()) {
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(AppUpdateManager.PENDING_INSTALL_RECOVERY_MESSAGE))
            return false
        }
        // Not during a Restart / Shut Down attempt: it may be about to restart without a weight-off
        // confirmation because Swonal owns the motor (claimed first, then checked; see
        // StockTonalControl.ownershipChangeInProgress).
        com.swonal.kiosk.util.StockTonalControl.tryClaimOwnershipChange()?.let { refusal ->
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(refusal))
            return false
        }
        val ok = try {
            var switched = localDaemon.switchToStockModeDirect()
            if (!switched && localDaemon.fetchDirectHealth() == null) {
                // The daemon doesn't answer. If it isn't installed (or stock already has the motor),
                // nothing of ours holds the motor: re-enable the stock motor service and apps with root
                // and open Stock Tonal, as the daemon's handoff would. A daemon that answers but refuses
                // (e.g. weight engaged), or one that is installed and may be restarting, never gets this.
                switched = withContext(Dispatchers.IO) {
                    runCatching {
                        StockHandoffFallback.returnMotorToStock(
                            su = { com.swonal.kiosk.util.BoundedShell.su(it, StockHandoffFallback.ROOT_TIMEOUT_MS) },
                            log = { android.util.Log.w("SwonalRepo", it) }
                        )
                    }.getOrDefault(false)
                }
            }
            if (!switched) {
                switched = if (hasRemoteSync()) {
                    // The Home Server may forward this to this Tonal's daemon: marked first, like
                    // the direct call.
                    com.swonal.kiosk.util.StockTonalControl.trackOwnershipChange {
                        try {
                            StockHandoffFallback.stockApiAccepted(api.switchToStockMode())
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                    }
                } else {
                    localDaemon.switchToStockModeDirect()
                }
            }
            switched
        } catch (e: com.swonal.kiosk.util.OwnershipUncertainty.MarkerNotSavedException) {
            // Not sent: the record that keeps Restart safe couldn't be saved first.
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(e.message.orEmpty()))
            return false
        } finally {
            com.swonal.kiosk.util.StockTonalControl.releaseOwnershipChange()
        }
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

    fun clearMotorFault() {
        if (_uiStateFlow.value.authRequired) return
        val pendingEvent = _uiStateFlow.value.safetyEvent
        scope.launch {
            val (ok, message) = localDaemon.clearMotorFaultDirect()
            if (ok) {
                _uiStateFlow.update { state ->
                    if (state.safetyEvent === pendingEvent) state.copy(safetyEvent = null) else state
                }
            }
            _effectsFlow.tryEmit(KioskEffect.ShowMessage(message))
        }
    }

    companion object {
        const val MAX_COACH_DELTA_LB = LocalAiCoachEngine.MAX_VOICE_DELTA_LB

        /** No count ([SetRepTracker.countId], which starts at 0): no released lift is recorded for one. */
        private const val NO_COUNT_ID = -1L

        /**
         * The coach's reply when the lifter tells it to turn the weight off ([askCoach]). It says the
         * weight off was asked for, not that the motor let go: only telemetry from the motor shows that
         * (before the first frame the dial reads off by default). It contains no weight-off phrase
         * ([LocalAiCoachEngine.isDisengageCommand]), so Voice hearing it spoken as written doesn't send
         * another weight off.
         */
        const val COACH_WEIGHT_OFF_REPLY = "Weight release requested."
        /** Shown for a tap on a coach suggestion made for the lifter before the one active now. */
        const val COACH_ACTION_OTHER_LIFTER = "That Coach suggestion was for another lifter. Ask the Coach again."

        /** A weight suggestion made for a bar move (bar totals) tapped on a handle move, or the other way. */
        const val COACH_ACTION_MOVE_CHANGED = "That Coach suggestion was for another move. Ask the Coach again."
        /** A coach step tapped while the dial's weight changed: nothing sent, and the button stays. */
        const val COACH_STEP_DIAL_MOVED = "The weight changed as you tapped. Tap again to step from it."
        /**
         * Home Assistant's workout_completed event describes the whole session (every lifter's sets and
         * volume), so its PR count is whole-session too; only the Nostr share is the owner's own.
         */
        fun workoutCompletedHaPayload(completed: WorkoutSession, sessionPrHits: List<PrHit>) = buildJsonObject {
            put("sessionId", completed.id)
            put("userId", completed.userId)
            put("routineName", completed.template?.name ?: "Free Lift")
            put("totalVolumeLb", round(completed.totalVolume).toInt())
            put("setsCount", PerSide.loggedSetCount(completed.setLogs))
            put("prCount", sessionPrHits.size)
        }
        /** safety_event reason for a button engage the daemon held (expect_accessory, see declareAccessory). */
        const val ACCESSORY_PENDING = "ACCESSORY_PENDING"
        /** safety_event reason for a button engage the daemon held (hold_button_engage, see updateButtonEngageHoldLocked). */
        const val STEP_LOAD_PENDING = "STEP_LOAD_PENDING"
        /** safety_event reason for a button engage the daemon held while an off-Tonal exercise is shown (off_tonal_step, see syncOffTonalHoldLocked). */
        const val OFF_TONAL_STEP = "OFF_TONAL_STEP"
        /** safety_event reason for a button engage the daemon held while a mode switch (Custom / Stock) runs. */
        const val MODE_SWITCH_IN_PROGRESS = "MODE_SWITCH_IN_PROGRESS"
        /** A cutout reported this soon after a release can be that released lift's ([CutoutAttribution]). */
        private const val CUTOUT_GRACE_MS = 500L
        private const val AUTO_ADJUST_WRITE_ATTEMPTS = 3
        private const val AUTO_ADJUST_RETRY_MS = 200L
        private const val PROMPT_SET_CHANGED = "The set changed while the rep prompt was open. Nothing was logged."
        private const val SET_CHANGED_BEFORE_PROMPT = "The set changed before the rep prompt opened. Nothing was logged."
        private const val RELEASE_FAILED = "Could not release the weight. Tap WEIGHT OFF, then log the set again."
        private const val NO_TELEMETRY =
            "Can't confirm the weight is off: no motor telemetry. Check the daemon, then log the set again."
        /** Server telemetry older than this does not confirm the weight state (local socket uses the same 2.5 s). */
        private const val TELEMETRY_LIVE_MS = 2_500L
        /** How often [motorUnreachableFlow] checks [isMotorSoftwareUnreachable]. */
        private const val MOTOR_UNREACHABLE_CHECK_MS = 250L
        /**
         * How long after [start] [isMotorSoftwareUnreachable] waits for a first frame: the daemon may
         * still be coming up (a Magisk boot script, after the kiosk's own start).
         */
        private const val MOTOR_SOFTWARE_STARTUP_GRACE_MS = 15_000L
        /** How many admitted queued starts [admittedQueuedStarts] remembers. */
        private const val MAX_ADMITTED_QUEUED_STARTS = 8
        /** How long a tap waits for a set log that is already running (it may be waiting for the weight to go off). */
        private const val LOG_SET_WAIT_MS = 10_000L
        /** How long a reload of remembered settings waits for the queued saves before keeping the cache as it is. */
        private const val REMEMBERED_RELOAD_WAIT_MS = 5_000L
        /**
         * How long the launch restore waits after an attempt that gave its claim back (no link carried
         * it, or the motor refused it) before the next weight-off frame may try again
         * ([maybeRestoreSettingsOnLaunch]).
         */
        private const val LAUNCH_RESTORE_RETRY_MS = 3_000L
        private const val LOG_SET_BUSY = "Still saving the last set. Nothing was logged; try again."
        private const val LIFTER_NOT_SWITCHED = "Couldn't load that lifter. The lifter wasn't switched; try again."

        /** Covers a slow framework shutdown; cleared early if the power action is aborted or fails. */
        const val POWER_ACTION_ENGAGE_BLOCK_MS = 60_000L

        /**
         * Engage block while the root restart / shut down command runs. Outlasts
         * DevicePower.COMMAND_TIMEOUT_MS (90 s); after that the power action either releases it (quick
         * failure) or holds it until reboot. The daemon maintenance lock is held throughout anyway.
         */
        const val POWER_COMMAND_ENGAGE_BLOCK_MS = 180_000L

        /**
         * How long after a motor link was last seen a command it didn't carry still holds a step
         * change ([motorLinkExpected]): longer than either link takes to notice a stall (2.5 s) and
         * retry (backoff up to 4 s local, 8 s server), so a link that drops and comes back holds
         * the step rather than show it without its setup. Only for a change that keeps the
         * attachment the motor was last told of: once a motor has been seen this run, one to
         * another attachment is held for as long as no link carries it (attachmentChangeUntold).
         */
        private const val MOTOR_LINK_GRACE_MS = 15_000L

        /**
         * How long after a `set_weight` went out a frame that came in can still have been built before
         * the daemon had it: a flagged one's for retireShownWeightSend, any for the base of the lifter's own change
         * (settleTapBase). A frame interval (30 Hz) and the link's latency, with room for a slow link.
         */
        private const val WEIGHT_SHOWN_AFTER_SEND_MS = 1_000L

        /** [tapBaseAndDial]'s reads of the send around the dial before it takes the last ones as they are. */
        private const val TAP_SNAPSHOT_TRIES = 3

        /** How often a direct socket whose `/health` couldn't be read is asked again ([probeHoldSupport]). */
        private const val HOLD_SUPPORT_PROBE_MS = 5_000L

        /**
         * How long after a held Companion step load's weight went out a live frame, with that weight still not settled
         * ([heldStepWeightShown]), has it sent again on the direct daemon socket ([resendHeldStepWeightLocked]): one
         * sent there is acknowledged well before then, and server-app forwards a load to the daemon as it comes in, so
         * one not on the motor by then was delayed or lost, or went through server-app, which nothing acknowledges.
         * Also the least time between two such resends while it is still not settled.
         */
        private const val HELD_WEIGHT_LAND_MS = 3_000L

        /** The daemon's default resistance profile, never experimental. */
        private const val STANDARD_PROFILE = "standard"
        /** At most this often (ms) [keepOffTonalAtLowestLocked] sends the lowest weight again. */
        private const val OFF_TONAL_CORRECTION_INTERVAL_MS = 1_000L
        /** Default [offTonalLowestEngagedGraceMs]: past the daemon's 3 s cap on confirming a refused press's disengage. */
        private const val OFF_TONAL_LOWEST_ENGAGED_GRACE_MS = 4_000L

        /** How many loads the dial was set to show [askedPctShown] still knows the asked % of. */
        private const val ASKED_LOADS_KEPT = 4

        /**
         * After the daemon refused a load (require_disengaged), how long loads the kiosk sends by
         * itself again wait at first (see noteLoadRefusal): longer than a frame or two, so the
         * frame showing why (weight on, link_lost) is in before anything is tried again.
         */
        private const val LOAD_REFUSAL_BACKOFF_MS = 1_000L
        private const val LOAD_REFUSAL_BACKOFF_MAX_MS = 30_000L
        /** Refusals this close together are one change's (its attachment and weight): one backoff step. */
        private const val LOAD_REFUSAL_BURST_MS = 500L
        /** Refusals further apart than this start the backoff over. */
        private const val LOAD_REFUSAL_STREAK_MS = 60_000L
        /** At most one refused-load message this often (each of a change's sends is refused on its own). */
        private const val LOAD_REFUSED_MESSAGE_GAP_MS = 3_000L

        fun findLibrespotDevice(devices: List<MusicDevice>): MusicDevice? {
            return devices.firstOrNull {
                it.name.contains("Tonal Speakers", ignoreCase = true) ||
                    it.name.contains("Tonal Gym", ignoreCase = true) ||
                    it.name.contains("librespot", ignoreCase = true)
            }
        }

        /**
         * [weightLb] as the dial sends it within [limits]: on its half pounds, or, where that rounding is
         * outside them, [weightLb] itself (a range end that isn't on a half pound, say a 60.3 LB top).
         * Outside [limits] only if both are: a caller that must not round a value outside [limits] in
         * checks [weightLb] itself.
         */
        private fun coachDialLoad(weightLb: Double, limits: WeightLimits): Double =
            (round(weightLb * 2.0) / 2.0).takeIf(limits::contains) ?: weightLb

        /**
         * Validates & clamps LLM-suggested actions and ignores untrusted LLM label text
         * so a prompt-injected or hallucinated response can never spoof a button label or spike load.
         * Keeps a weight step (at most [MAX_COACH_DELTA_LB] either way), a weight target (inside
         * [limits]) and a rest skip, labeled in the lifter's [unit]; a step or target that isn't a
         * finite number is dropped. A target carries the load the dial sends for it as shown
         * ([CoachSuggestedAction.offeredLb], [coachDialLoad] within [limits]), the only one a tap sends.
         */
        fun sanitizeCoachAction(
            raw: CoachSuggestedAction?,
            unit: String = "LB",
            limits: WeightLimits = WeightLimits.DEFAULT,
            barTotal: Boolean = false
        ): CoachSuggestedAction? {
            if (raw == null) return null
            return when (raw.type) {
                "set_weight_delta" -> {
                    val delta = raw.deltaLb?.takeIf { it.isFinite() }
                        ?.coerceIn(-MAX_COACH_DELTA_LB, MAX_COACH_DELTA_LB) ?: return null
                    if (delta == 0.0) return null
                    val sign = if (delta > 0) "+" else "-"
                    // Per arm; on a bar move ([barTotal]) labelled as the change in the bar total.
                    val amount = LocalAiCoachEngine.coachWeightText(abs(delta), unit, barTotal = barTotal)
                    CoachSuggestedAction(type = "set_weight_delta", deltaLb = delta, label = "Adjust $sign$amount", barTotal = barTotal)
                }
                "set_weight_target" -> {
                    // On a bar move within the bar's per-arm range ([BarWeight.perArmLimits]: 100 lb on a Tonal 1).
                    val range = BarWeight.perArmLimits(limits, barTotal)
                    val target = raw.weightLb?.takeIf { it.isFinite() }?.let(range::clamp) ?: return null
                    // Labeled with the load a tap sends, not the target before the dial's rounding.
                    val offered = coachDialLoad(target, range)
                    CoachSuggestedAction(
                        type = "set_weight_target",
                        weightLb = target,
                        label = "Set ${LocalAiCoachEngine.coachWeightText(offered, unit, exact = false, barTotal = barTotal)}",
                        offeredLb = offered,
                        barTotal = barTotal
                    )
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
private fun monotonicNowMs(): Long = nanoTimeToMonotonicMs(System.nanoTime())

private fun nanoTimeToMonotonicMs(nanoTime: Long): Long =
    (nanoTime - MONOTONIC_BASE_NS) / 1_000_000L + MONOTONIC_OFFSET_MS

// System.nanoTime's origin is arbitrary (it can be negative): count from class load instead, plus an
// hour, so every reading is positive and a 0 ("never") always compares as long ago.
private val MONOTONIC_BASE_NS = System.nanoTime()
private const val MONOTONIC_OFFSET_MS = 3_600_000L

private fun Map<String, String>.withEntry(key: String, value: String?): Map<String, String> =
    if (value == null) this - key else this + (key to value)
