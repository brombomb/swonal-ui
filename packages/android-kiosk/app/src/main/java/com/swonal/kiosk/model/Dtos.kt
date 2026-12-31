package com.swonal.kiosk.model

import kotlinx.serialization.KSerializer
import com.swonal.kiosk.heartrate.HeartRateLiveSnapshot
import com.swonal.kiosk.heartrate.HeartRateSummary
import kotlinx.serialization.SerialName
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object FlexibleBooleanSerializer : KSerializer<Boolean> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("FlexibleBoolean", PrimitiveKind.BOOLEAN)

    override fun deserialize(decoder: Decoder): Boolean {
        if (decoder is JsonDecoder) {
            val el = decoder.decodeJsonElement()
            if (el is JsonPrimitive) {
                el.booleanOrNull?.let { return it }
                el.intOrNull?.let { return it != 0 }
                val str = el.content.trim().lowercase()
                if (str == "true" || str == "1") return true
                if (str == "false" || str == "0") return false
            }
            return false
        }
        return runCatching { decoder.decodeBoolean() }.getOrDefault(false)
    }

    override fun serialize(encoder: Encoder, value: Boolean) {
        encoder.encodeBoolean(value)
    }
}

val SwonalJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    encodeDefaults = true
}

@Serializable
data class CableData(
    val position: Double = 0.0,
    val velocity: Double = 0.0,
    /**
     * Not measured per cable: the board reports one applied weight, which each cable pulls in full. Since the daemon
     * fix this equals the frame's applied weight on both sides (weight off: 0); older daemons sent half of it.
     */
    @SerialName("load_lb") val loadLb: Double = 0.0
)

@Serializable
data class ArmAxis(
    val left: Int = 4,
    val right: Int = 4,
    @SerialName("left_unlocked")
    @Serializable(with = FlexibleBooleanSerializer::class)
    val leftUnlocked: Boolean = false,
    @SerialName("right_unlocked")
    @Serializable(with = FlexibleBooleanSerializer::class)
    val rightUnlocked: Boolean = false
)

@Serializable
data class ArmPositions(
    val height: ArmAxis = ArmAxis(4, 4),
    val rotation: ArmAxis = ArmAxis(2, 2),
    val angle: ArmAxis = ArmAxis(1, 1)
)

@Serializable
data class TelemetryFrame(
    val mode: String = "CUSTOM",
    @SerialName("weight_enabled") val weightEnabled: Boolean = false,
    @SerialName("target_weight_lb") val targetWeightLb: Double = 25.0,
    @SerialName("applied_resistance_lb") val appliedResistanceLb: Double = 0.0,
    @SerialName("profile_mode") val profileMode: String = "standard",
    @SerialName("modifier_pct") val modifierPct: Int = 0,
    @SerialName("rep_count") val repCount: Int = 0,
    val accessory: String = "HANDLES",
    @SerialName("left_cable") val leftCable: CableData = CableData(),
    @SerialName("right_cable") val rightCable: CableData = CableData(),
    @SerialName("arm_positions") val armPositions: ArmPositions = ArmPositions(),
    /**
     * Set by the server on a frame it replays from its cache (to a client that just connected, or
     * when the daemon is unreachable), not one the daemon just sent: shown, but never evidence of
     * the motor's current state.
     */
    val snapshot: Boolean = false,
    /**
     * Set by the daemon while its link to the motor board is down and it reconnects: the values
     * aren't live, and it refuses any load sent with `require_disengaged` (code LINK_LOST). Older
     * daemons never send it.
     */
    @SerialName("link_lost") val linkLost: Boolean = false,
    /**
     * Bridge state reported by tonal-daemon (e.g. "IDLE_WEIGHT_OFF", "ENGAGED", "FAULT",
     * "STOCK_MODE"). Older daemons omit this field.
     */
    @SerialName("motor_state") val motorState: String? = null,
    /**
     * Set by the daemon while [motorState] reads FAULT only because a refused handle / bar press is confirming
     * its disengage (the board latched the press on by itself), for at most ~3 s. The press's own `safety_event`
     * follows: its hold's reason once the board confirms off, else HELD_PRESS_NOT_CONFIRMED_OFF (a cutout),
     * which can come later than that if a disengage write is still going out. Older daemons never send it.
     */
    @SerialName("held_press_confirming") val heldPressConfirming: Boolean = false,
    /** The motor's own base and spotted weight (MotorTelemetry words 3 and 7; the mock daemon simulates them) while engaged, else null
     *  (older daemons never send them). Read only to tell which reps an assist made lighter ([AssistedRepTracker]); never to drive the motor. */
    @SerialName("motor_base_weight_lb") val motorBaseWeightLb: Double? = null,
    @SerialName("spotted_weight_lb") val spottedWeightLb: Double? = null,
    /**
     * The motor board moved the load's start point to where the cables were held still: no pull until they go in past
     * it, with the weight still on. Set by the daemon until the load is back or the weight is off; older daemons never
     * send it. Shown as a notice ([StartPointNotice]); never a reason to send the motor anything.
     */
    @SerialName("start_point_moved") val startPointMoved: Boolean = false
) {
    /**
     * Whether this frame's FAULT is one to show (the banner and Recover Motor): a FAULT, but not the provisional
     * one of a refused press the daemon is still confirming ([heldPressConfirming]), which ends in that press's
     * `safety_event`. Everything that decides whether the weight may be on still reads [motorState].
     */
    val faultShown: Boolean
        get() = motorState == "FAULT" && !heldPressConfirming
}

/** When the "start point moved" notice shows. */
object StartPointNotice {
    /**
     * Only for a live frame with the weight on. [motorUnreachable]: frames stopped, so the last one says nothing about
     * now. Under a motor fault or a lost link the red banner has the screen to itself.
     */
    fun isShown(frame: TelemetryFrame, motorUnreachable: Boolean): Boolean =
        frame.startPointMoved && frame.weightEnabled && !frame.snapshot && !motorUnreachable &&
            !frame.linkLost && frame.motorState != "FAULT"
}

@Serializable
data class User(
    val id: String,
    val name: String,
    val avatarColor: String = "#3B82F6",
    val preferredMusicProvider: String = "spotify",
    val themeMode: String = "dark",
    val accentColor: String = "#00F0FF",
    val weightUnit: String = "LB",
    val createdAt: String = "",
    val updatedAt: String = "",
    /** First day of the week as a java.util.Calendar day constant; null = device region default. */
    val weekStart: Int? = null
)

@Serializable
data class Exercise(
    val id: String,
    val name: String,
    val muscleGroup: String,
    val accessory: String = "HANDLES",
    val recommendedHeight: Int = 4,
    val recommendedRotation: Int = 2,
    val recommendedAngle: Int = 1,
    val unilateral: Boolean = false,
    val notes: String? = null,
    val mediaUrl: String? = null,
    /** Acceptable positions (see ArmPositionSets); empty = only the recommended value. */
    val allowedHeights: List<Int> = emptyList(),
    val allowedRotations: List<Int> = emptyList(),
    val allowedAngles: List<Int> = emptyList(),
    /** Built-in catalog key (packages/catalog); null = the user's own exercise. */
    val catalogKey: String? = null,
    val catalogRev: Int? = null,
    /** Every muscle group the move works, main one ([muscleGroup]) first; rows read from the DB carry at least one. */
    val muscleGroups: List<String> = emptyList(),
    /** "tonal" or "off-tonal" (see [ExerciseFields]). */
    val place: String = ExerciseFields.PLACE_TONAL,
    /** "together", "alternating" or "one-side"; [unilateral] is always sides != together. */
    val sides: String = ExerciseFields.defaultSides(unilateral),
    /** "reps" or "time". */
    val tracking: String = ExerciseFields.TRACKING_REPS
)

/**
 * The exercise fields added with the catalog's part 3 (muscleGroups, place, sides, tracking), and the
 * rules that keep them consistent with the older muscle_group / unilateral columns. Same rules as
 * server-app's utils/exerciseFields.ts.
 *
 * Each is stored nullable: NULL means "no value yet" (a row written before these fields existed, or
 * by an older peer that doesn't send them); reads use the effective value. Creates on this version
 * store all four and no write clears one; an update stores only what it changes, so an unset field
 * is never filled with a guess (see SwonalDatabase.updateExercise).
 */
object ExerciseFields {
    const val PLACE_TONAL = "tonal"
    const val PLACE_OFF_TONAL = "off-tonal"
    const val SIDES_TOGETHER = "together"
    const val SIDES_ALTERNATING = "alternating"
    const val SIDES_ONE_SIDE = "one-side"
    const val TRACKING_REPS = "reps"
    const val TRACKING_TIME = "time"

    val PLACES = listOf(PLACE_TONAL, PLACE_OFF_TONAL)

    /** At most this many muscle groups per exercise (REST and the resolver below; server-app's sync limit). */
    const val MAX_MUSCLE_GROUPS = 12
    val SIDES = listOf(SIDES_TOGETHER, SIDES_ALTERNATING, SIDES_ONE_SIDE)
    val TRACKINGS = listOf(TRACKING_REPS, TRACKING_TIME)

    fun defaultSides(unilateral: Boolean): String = if (unilateral) SIDES_ONE_SIDE else SIDES_TOGETHER

    fun placeOrNull(v: String?): String? = v?.takeIf { it in PLACES }
    fun sidesOrNull(v: String?): String? = v?.takeIf { it in SIDES }
    fun trackingOrNull(v: String?): String? = v?.takeIf { it in TRACKINGS }

    /** Trims values, drops blanks and duplicates; the order of first appearance is kept. */
    fun cleanMuscleGroups(groups: List<String>?): List<String> =
        groups.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** The stored list, or [muscleGroup] when there is none. */
    fun effectiveMuscleGroups(stored: List<String>?, muscleGroup: String): List<String> =
        cleanMuscleGroups(stored).ifEmpty { listOf(muscleGroup) }

    fun effectiveSides(stored: String?, unilateral: Boolean): String = sidesOrNull(stored) ?: defaultSides(unilateral)

    /** What a write stores: null = leave that column as it is. */
    data class SidesWrite(val sides: String?, val unilateral: Boolean?)

    /**
     * Keeps sides and unilateral consistent on a write. [sides] wins when given. A writer that sends only
     * [unilateral] keeps a stored sides value that still agrees with it, turns together into one-side
     * (true) or anything into together (false), and leaves an unset sides unset (it follows unilateral).
     */
    fun resolveSidesWrite(sides: String?, unilateral: Boolean?, storedSides: String?): SidesWrite {
        val given = sidesOrNull(sides)
        if (given != null) return SidesWrite(given, given != SIDES_TOGETHER)
        if (unilateral == null) return SidesWrite(null, null)
        val current = sidesOrNull(storedSides) ?: return SidesWrite(null, unilateral)
        if (!unilateral) return SidesWrite(SIDES_TOGETHER, false)
        return SidesWrite(if (current == SIDES_TOGETHER) SIDES_ONE_SIDE else current, true)
    }

    /** What a write stores: null = leave that column as it is. */
    data class MuscleGroupsWrite(val muscleGroup: String?, val muscleGroups: List<String>?)

    /**
     * Keeps muscleGroup = muscleGroups[0] on a write. A non-empty list sets both. A writer that sends only
     * [muscleGroup] moves it to the front of a stored list, or leaves an unset list unset. A full list
     * drops its last group to stay within [MAX_MUSCLE_GROUPS], so the result always passes sync.
     */
    fun resolveMuscleGroupsWrite(muscleGroup: String?, muscleGroups: List<String>?, storedList: List<String>?): MuscleGroupsWrite {
        val list = cleanMuscleGroups(muscleGroups)
        if (list.isNotEmpty()) return MuscleGroupsWrite(list.first(), list)
        val group = muscleGroup?.trim()?.takeIf { it.isNotEmpty() } ?: return MuscleGroupsWrite(null, null)
        val stored = cleanMuscleGroups(storedList)
        if (stored.isEmpty() || stored.first() == group) return MuscleGroupsWrite(group, null)
        return MuscleGroupsWrite(group, (listOf(group) + stored.filter { it != group }).take(MAX_MUSCLE_GROUPS))
    }

    /** Encoded muscle_groups column (JSON array of strings). */
    fun encodeMuscleGroups(groups: List<String>): String =
        com.swonal.kiosk.db.CatalogHash.stringify(cleanMuscleGroups(groups))

    /** Stored muscle_groups JSON; NULL, '[]' or junk = none (reads as [muscle_group]). */
    fun decodeMuscleGroups(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { SwonalJson.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrNull()?.let { cleanMuscleGroups(it) }.orEmpty()
    }
}

@Serializable
data class SetTarget(
    val reps: Int? = null,
    val seconds: Int? = null,
    val programLoadPct: Double? = null,
    val mode: String? = null,
    val modifierPct: Int? = null,
    val restSeconds: Int? = null,
    val sourceSet: String? = null,
    val note: String? = null
)

@Serializable
data class WorkoutBlockItem(
    val exerciseId: String,
    val sets: Int = 3,
    val targetReps: Int = 10,
    val mode: String = "standard",
    val modifierPct: Int = 0,
    /**
     * The step's fixed weight, always loaded as typed. Ignored on personalized program steps and on ordinary AUTO steps for lifters with
     * Auto-Adjust ON, which use their remembered weight.
     */
    val targetWeightLb: Double = 25.0,
    /** HANDLES / BAR / ROPE for this item; null = the lifter's default, else the exercise's accessory. */
    val accessory: String? = null,
    /** "Auto": Swonal picks the first-time starting weight for lifters with Auto-Adjust Weights ON. */
    val autoWeight: Boolean = false,
    val targetSeconds: Int? = null,
    val sourceSet: String? = null,
    /** Imported percentage of this lifter's working weight, independent of the curve modifier. */
    val programLoadPct: Double? = null,
    val setTargets: List<SetTarget>? = null,
    val note: String? = null,
    /**
     * Run each set as two steps, Side 1 then Side 2 (same target, weight and mode). null = follow the
     * exercise: on for a "one-side" move ([ExerciseFields.SIDES_ONE_SIDE]), off otherwise. false opts a
     * one-side move out (one step per set); true opts any move in. See [Units.flattenTemplateBlocks].
     */
    val perSide: Boolean? = null,
    /** What the coach says, one entry per set in order; fewer entries leave the later sets silent. */
    val coach: List<CoachLines>? = null
)

@Serializable
data class WorkoutBlock(
    val blockType: String = "STRAIGHT_SET",
    val restSeconds: Int = 60,
    val items: List<WorkoutBlockItem> = emptyList(),
    /** Time to change equipment before this block's first set, in place of the rest after the block before. Null or 0: no setup time. */
    val setupSeconds: Int? = null,
    /** What the coach says around the whole workout, by date. Only read on a routine's first block. */
    val coachDays: List<CoachDay>? = null
)

/** What the coach says at one set ([com.swonal.kiosk.model.CoachDirector]). */
@Serializable
data class CoachLines(
    /** When the set comes up, before the weight goes on. */
    val setup: String? = null,
    /** When the weight goes on. */
    val go: String? = null,
    /** A couple of reps in. */
    val feel: String? = null,
    /** At two reps left. */
    val next: String? = null
)

/** What the coach says around one day's workout. */
@Serializable
data class CoachDay(
    /** YYYY-MM-DD; null: any day without its own entry. */
    val date: String? = null,
    val intro: List<String>? = null,
    /** Said in the longest setup time, on [date] itself only. */
    val fact: String? = null,
    /** Said instead when the workout is done on another day. */
    val spareFact: String? = null,
    val finish: List<String>? = null
)

@Serializable
data class WorkoutTemplate(
    val id: String,
    val userId: String,
    val name: String,
    val description: String? = null,
    val blocksJson: String = "[]",
    val blocks: List<WorkoutBlock> = emptyList(),
    val scheduleDays: List<Int> = emptyList(),
    val createdAt: String = "",
    val updatedAt: String = "",
    /** When it was archived (ISO): hidden from the main routine list, still startable, restorable. null = not archived. */
    val archivedAt: String? = null,
    /** When a session using it was last completed (ISO), for the "Recently done" sort. null = never. */
    val lastCompletedAt: String? = null
)

data class RoutineStep(
    val blockIndex: Int,
    val blockType: String,
    val itemIndex: Int,
    val exerciseId: String,
    val setNumber: Int,
    val totalSetsInItem: Int,
    val targetReps: Int,
    val targetWeightLb: Double,
    val mode: String,
    val modifierPct: Int,
    val restSeconds: Int,
    /** The routine item's accessory pick (see [WorkoutBlockItem.accessory]); null = not picked. */
    val accessory: String? = null,
    val autoWeight: Boolean = false,
    val targetSeconds: Int? = null,
    val sourceSet: String? = null,
    /** Imported percentage of this lifter's working weight, independent of the curve modifier. */
    val programLoadPct: Double? = null,
    val note: String? = null,
    /** The block's setup time, on its first step only; 0 = none. */
    val setupSeconds: Int = 0,
    /** 1 or 2 on the two steps of a per-side set ([WorkoutBlockItem.perSide]); null on any other step. */
    val side: Int? = null,
    val coach: CoachLines? = null,
    /** On the routine's first step only. */
    val coachDays: List<CoachDay>? = null
) {
    // Reduced and timed steps still load personalized weights, but don't train the saved
    // rep-goal weight or use up this exercise's First Set Only allowance.
    val progressionEligible: Boolean
        get() = autoWeight && targetSeconds == null && (programLoadPct == null ||
            (programLoadPct == 100.0 && blockType != "WARMUP"))

    fun targetLabel(): String = when {
        targetSeconds == null -> "$targetReps reps"
        targetReps == 1 -> "$targetSeconds sec"
        else -> "$targetReps reps · $targetSeconds sec"
    }
}

@Serializable
data class QueuedWorkoutPayload(
    val userId: String = "",
    val templateId: String = "",
    val templateName: String = "",
    val description: String? = null,
    val blocks: List<WorkoutBlock> = emptyList(),
    val queuedAt: String = ""
)

@Serializable
data class SharedSessionState(
    val activeUserId: String = "",
    val partnerModeEnabled: Boolean = false,
    val partnerUserIds: List<String> = emptyList(),
    val activePartnerIndex: Int = 0,
    val activeSessionId: String? = null,
    val activeExerciseId: String? = null,
    val queuedWorkout: QueuedWorkoutPayload? = null,
    val restTimerEndsAt: Long? = null
)

@Serializable
data class AppStateResponse(
    val sessionState: SharedSessionState = SharedSessionState(),
    val daemonConnected: Boolean = false,
    val experimentalModesEnabled: Boolean = false,
    /** The modes this server's routine create/update accepts ([Units.ROUTINE_MODES] on the kiosk). */
    val routineModes: List<String> = emptyList(),
    val users: List<User> = emptyList(),
    val exercises: List<Exercise> = emptyList(),
    val templates: List<WorkoutTemplate> = emptyList(),
    val heartRate: HeartRateLiveSnapshot? = null
)

@Serializable
data class SetLogExerciseSummary(
    val name: String = "",
    val muscleGroup: String = "",
    val accessory: String = "HANDLES"
)

@Serializable
data class SetLog(
    val id: String = "",
    val sessionId: String = "",
    val userId: String = "",
    val exerciseId: String = "",
    val setNumber: Int = 1,
    val mode: String = "standard",
    val modifierPct: Int = 0,
    val weightLb: Double = 0.0,
    val repsCompleted: Int = 0,
    val volumeLb: Double? = null,
    val rpe: Double? = null,
    /** Lighter reps an assist gave the set, apart from [repsCompleted] ([SetVolume]); null = not measured. */
    val assistedReps: Int? = null,
    val assistedVolumeLb: Double? = null,
    /** The routine's plan for this set ([SetPlan]); null for a free lift or an older set. */
    val targetReps: Int? = null,
    val targetWeightLb: Double? = null,
    val blockIndex: Int? = null,
    val stepIndex: Int? = null,
    /** How long the set and the break before it took; null = not measured. */
    val timing: SetTiming? = null,
    /** Which side of a one-side move's set (1 or 2, see [SetPlan.side]); null for any other set or an older one. */
    val side: Int? = null,
    val timestamp: String = "",
    val createdAt: String = "",
    val exercise: SetLogExerciseSummary? = null
)

@Serializable
data class SessionTemplateSummary(
    val name: String = ""
)

@Serializable
data class WorkoutSession(
    val id: String,
    val userId: String,
    val templateId: String? = null,
    val startedAt: String = "",
    val completedAt: String? = null,
    val totalVolume: Double = 0.0,
    val template: SessionTemplateSummary? = null,
    val setLogs: List<SetLog> = emptyList(),
    val heartRateSummary: HeartRateSummary? = null
)

@Serializable
data class PartnerRotation(
    val rotatedToUserId: String,
    val targetWeightLb: Double,
    /**
     * Never in the payload: the partner's weight for the routine step they lift next when it differs
     * from the logged set (another exercise, mode or %), in that step's mode and %: for the kiosk's own
     * log, sent with the advance to it; for a Companion's log that names its next step, sent with the
     * switch to the partner while the kiosk runs no routine of its own. In the engine's result
     * [targetWeightLb] is still the one for the logged set's exercise (the kiosk's own log sends it at
     * once; the answer to a Companion's log carries the weight loaded). Null: no such step, or a failed
     * lookup (on the kiosk's own log, flagged with [nextStepLookupFailed]).
     */
    @Transient val nextStepTargetLb: Double? = null,
    /**
     * The kiosk's own routine log only, never in the payload: there is such a step, but the partner's
     * weight for it couldn't be worked out ([nextStepTargetLb] is null for that reason). The kiosk then
     * holds the logged step rather than show the next one over the logged set's load.
     */
    @Transient val nextStepLookupFailed: Boolean = false
)

@Serializable
data class SetLogResponse(
    val setLog: SetLog,
    val newPr: Boolean = false,
    val totalVolume: Double = 0.0,
    val partnerRotation: PartnerRotation? = null,
    /**
     * Work-In is on but this set made no rotation (another client's log of the same set rotated
     * first, another lifter's set, or a rotation the kiosk didn't apply): the partner's turn may
     * already be loaded, so the logging web client loads no next step. As `server-app` answers.
     * Not for the active lifter's Side 1 set: that keeps their turn (Side 2 is theirs), see
     * [com.swonal.kiosk.model.PerSide.keepsWorkInTurn].
     */
    val partnerTurnHeld: Boolean = false,
    /** The lifter's first counted set of this exercise (a "first", not a PR). Absent from older engines. */
    val firstTime: Boolean = false,
    /** The best set this PR beat (base weight / reps); null when not a PR or unknown. */
    val previousBestWeightLb: Double? = null,
    val previousBestReps: Int? = null
)

/**
 * Last-used settings for one lifter on one exercise (weight, mode, accessory, and rep outcome), kept
 * separately per [scope]: Free Lift, and each routine rep goal. That way a heavy Free Lift single, or the
 * top set of a 5-rep step, never becomes the weight of a 12-rep step on the same move.
 */
@Serializable
data class ExercisePref(
    val userId: String,
    val exerciseId: String,
    val weightLb: Double,
    val mode: String = "standard",
    val modifierPct: Int = 0,
    val accessory: String = "HANDLES",
    val lastReps: Int? = null,
    /** Rep goal of the last set when it was done inside a routine; null for Free Lift sets. */
    val lastTargetReps: Int? = null,
    val updatedAt: String = "",
    /** [SCOPE_FREE_LIFT], or [routineScope] of the step's rep goal. */
    val scope: String = SCOPE_FREE_LIFT
) {
    companion object {
        const val SCOPE_FREE_LIFT = "free"

        /**
         * The attachment the lifter last used on the exercise, in Free Lift or a routine (only its accessory
         * means anything): what [KioskUiState.accessoryFor] uses before their default. Kept apart from the
         * routine rep-goal rows, so a fixed routine step never feeds an AUTO step's remembered weight.
         */
        const val SCOPE_ATTACHMENT = "attachment"

        fun routineScope(targetReps: Int): String = "routine:$targetReps"

        /** Scope a set belongs to: its routine rep goal, else Free Lift. */
        fun scopeFor(routineTargetReps: Int?): String =
            if (routineTargetReps != null) routineScope(routineTargetReps) else SCOPE_FREE_LIFT
    }
}

@Serializable
data class PersonalRecord(
    val id: String = "",
    val userId: String = "",
    val exerciseId: String = "",
    val oneRepMaxEst: Double = 0.0,
    val maxWeightLb: Double = 0.0,
    val updatedAt: String = "",
    val exercise: Exercise? = null
)

@Serializable
data class OverloadSuggestion(
    val ready: Boolean = false,
    val recommendedBumpLb: Double = 0.0,
    val recommendedWeightLb: Double = 0.0,
    val lastWeightLb: Double? = null,
    val lastReps: Int? = null,
    val reason: String = ""
)

@Serializable
data class DemoPipResponse(
    val enabled: Boolean = true
)

@Serializable
data class MusicPlaybackState(
    val isPlaying: Boolean = false,
    val trackName: String = "",
    val artistName: String = "",
    val albumName: String = "",
    val artworkUrl: String? = null,
    val progressMs: Long = 0L,
    val durationMs: Long = 0L,
    val activeDeviceId: String? = null,
    val volumePct: Int? = 70,
    val isDucked: Boolean = false,
    val isConnected: Boolean = false
)

@Serializable
data class MusicProviderCapabilities(
    val supportsConnectDevices: Boolean = false,
    val supportsVolumeDucking: Boolean = false,
    val supportsPlaylists: Boolean = false
)

@Serializable
data class MusicProviderInfo(
    val id: String,
    val displayName: String,
    val configured: Boolean = false,
    val capabilities: MusicProviderCapabilities = MusicProviderCapabilities()
)

@Serializable
data class MusicPlaylist(
    val id: String,
    val name: String,
    val uri: String,
    val artworkUrl: String? = null,
    val trackCount: Int = 0
)

@Serializable
data class MusicTrack(
    val id: String,
    val name: String,
    val uri: String,
    val artistName: String = "",
    val albumName: String = "",
    val durationMs: Long = 0L,
    val artworkUrl: String? = null
)

@Serializable
data class MusicDevice(
    val id: String,
    val name: String,
    val type: String = "Speaker",
    val isActive: Boolean = false,
    val volumePct: Int = 70
)

@Serializable
data class MusicFavoritesResponse(
    val playlistIds: List<String> = emptyList()
)

@Serializable
data class DaemonHealth(
    val status: String = "unknown",
    val state: String = "DISCONNECTED",
    val mode: String = "CUSTOM",
    @SerialName("weight_enabled") val weightEnabled: Boolean = false,
    @SerialName("target_weight_lb") val targetWeightLb: Double = 25.0,
    @SerialName("profile_mode") val profileMode: String = "standard",
    @SerialName("modifier_pct") val modifierPct: Int = 0,
    val accessory: String = "HANDLES",
    @SerialName("rep_count") val repCount: Int = 0,
    @SerialName("mock_mode") val mockMode: Boolean = false,
    // The daemon's configured safety range; null from daemons that don't report it.
    @SerialName("minimum_resistance_lb") val minimumResistanceLb: Double? = null,
    @SerialName("maximum_resistance_lb") val maximumResistanceLb: Double? = null,
    // The Tonal model's own per-cable limit (100 Tonal 1, 125 Tonal 2), its name and where the daemon got it
    // (serial, config, default); null from daemons older than per-model limits.
    @SerialName("model_max_per_cable_lb") val modelMaxPerCableLb: Double? = null,
    @SerialName("machine_model") val machineModel: String? = null,
    @SerialName("machine_model_source") val machineModelSource: String? = null,
    // Whether the daemon holds button engages for a step load now (hold_button_engage); null from
    // daemons without the command, which ignore it.
    @SerialName("step_load_hold") val stepLoadHold: Boolean? = null,
    // Whether the daemon runs a combined mode ("chains+burnout"); null from daemons older than combined modes.
    @SerialName("composite_modes") val compositeModes: Boolean? = null
)

@Serializable
data class CalibrationOffsets(
    val left: Double = 0.0,
    val right: Double = 0.0
)

@Serializable
data class CalibrationStatus(
    val state: String = "UNKNOWN",
    @SerialName("mock_mode") val mockMode: Boolean = false,
    val port: String = "",
    @SerialName("expected_board") val expectedBoard: String = "",
    @SerialName("expected_firmware") val expectedFirmware: String = "",
    @SerialName("zero_offsets") val zeroOffsets: CalibrationOffsets = CalibrationOffsets(),
    @SerialName("last_calibrated_at") val lastCalibratedAt: Double? = null,
    @SerialName("bar_tilt_threshold_delta") val barTiltThresholdDelta: Double = 35.0,
    @SerialName("bar_tilt_dwell_ms") val barTiltDwellMs: Double = 250.0
)

@Serializable
data class HomeAssistantEvent(
    val topic: String = "",
    val timestamp: String = "",
    val summary: String = ""
)

@Serializable
data class HomeAssistantStatus(
    val mqttConfigured: Boolean = false,
    val mqttConnected: Boolean = false,
    val mqttTopicPrefix: String = "swonal",
    val lastMqttError: String? = null,
    val webhookConfigured: Boolean = false,
    val webhookUrl: String? = null,
    val haUrl: String? = null,
    val haRestConfigured: Boolean = false,
    val recentEvents: List<JsonObject> = emptyList()
)

@Serializable
data class NetworkInfo(
    val primaryIp: String? = null,
    val ips: List<String> = emptyList(),
    val port: Int = 3000,
    val publicUrl: String? = null,
    val publicUrlOverride: String? = null,
    val companionBaseUrl: String? = null
)

@Serializable
data class AuthStatus(
    val enabled: Boolean = false,
    val authenticated: Boolean = true,
    val trustLocalhost: Boolean = true,
    val isLocalhostBypass: Boolean = false,
    val envLocked: Boolean = false
)

@Serializable
data class CoachProviderOption(
    val id: String,
    val label: String
)

@Serializable
data class CoachConfig(
    val provider: String = "local",
    val model: String = "",
    val hasApiKey: Boolean = false,
    val keyHint: String? = null,
    val baseUrl: String? = null,
    val supportedProviders: List<CoachProviderOption> = emptyList()
)

/**
 * What the coach offers to do. The kiosk keeps only `set_weight_delta` (by [deltaLb]),
 * `set_weight_target` (to [weightLb]; both canonical pounds) and `skip_rest`
 * (SwonalRepository.sanitizeCoachAction), and applies one only when the lifter taps it.
 */
@Serializable
data class CoachSuggestedAction(
    val type: String,
    val deltaLb: Double? = null,
    /** A weight target, canonical lb. The coach HTTP payloads (`/api/coach/ask`) name it `targetLb`. */
    val weightLb: Double? = null,
    val label: String = "",
    /**
     * The lifter whose question this suggestion answers, set as the kiosk shows it: only they can
     * apply it. Kiosk-side only, never in a payload.
     */
    @Transient val answeredForUserId: String? = null,
    /**
     * For a `set_weight_target`: the load the dial sends for it when its button is shown, canonical lb
     * (SwonalRepository.sanitizeCoachAction: on the dial's half pounds, or a range end that isn't,
     * as itself), which its label shows. A tap sends exactly this, or nothing. Kiosk-side only, never
     * in a payload.
     */
    @Transient val offeredLb: Double? = null,
    /**
     * The suggestion was made and labelled for a Smart Bar move ([BarWeight]): its label shows bar totals (its
     * numbers are per arm). A tap applies it only while the move still is one. Kiosk-side only, never in a payload.
     */
    @Transient val barTotal: Boolean = false
)

@Serializable
data class CoachAskResponse(
    val provider: String = "local",
    val model: String = "",
    val reply: String = "",
    val suggestedAction: CoachSuggestedAction? = null
)

@Serializable
data class SafetyEvent(
    val reason: String = "SAFETY_CUTOUT",
    val delta: Double? = null,
    val timestamp: Double = 0.0
)

@Serializable
data class HandleEvent(
    val action: String = "",
    val source: String = "ble",
    val timestamp: Double? = null,
    /** Set by the kiosk, never sent: the daemon held this press (HeldButtonPressMatcher), so nothing toggled. */
    @kotlinx.serialization.Transient val heldByDaemon: Boolean = false
)

@Serializable
data class PrHit(
    val exerciseName: String,
    val oneRepMaxEst: Double,
    val weightLb: Double,
    val reps: Int,
    /** Who set it (partner mode collects several lifters' PRs in one session); "" = unknown. */
    val userId: String = "",
    /**
     * The record this PR beat: its base weight (`pr_events.prev_weight_lb`; a bodyweight exercise's
     * record is its reps, whatever weight it carried). Null when unknown, e.g. a summary saved by a
     * build from before this field.
     */
    val prevWeightLb: Double? = null,
    /** The record this PR beat: its reps (`pr_events.prev_reps`). Null when unknown, like [prevWeightLb]. */
    val prevReps: Int? = null
)

/** The PRs [userId] set themself; a hit with no recorded lifter counts as theirs. */
fun List<PrHit>.ownedBy(userId: String): List<PrHit> = filter { it.userId.isEmpty() || it.userId == userId }

/**
 * Field on set_weight / set_accessory: the daemon refuses the load if the weight is engaged, or its
 * motor board link is down, when it runs (DECISIONS.md, `require_disengaged`). Kiosk-started loads
 * set it; the lifter's own +/-, mode and attachment buttons don't. Daemons from before it ignore it.
 */
const val REQUIRE_DISENGAGED = "require_disengaged"
/** [WsInboundMessage.ServerError.code] of a load refused with the weight engaged. */
const val LOAD_REFUSED_ENGAGED = "ENGAGED"
/** [WsInboundMessage.ServerError.code] of a load refused while the motor board link is down. */
const val LOAD_REFUSED_LINK_LOST = "LINK_LOST"

sealed interface WsInboundMessage {
    data object Pong : WsInboundMessage
    data class DaemonStatus(val connected: Boolean) : WsInboundMessage
    /**
     * [fromPairedKiosk]: the server relayed another kiosk's frame (`source: "kiosk"`), which it shows in place of
     * its own daemon's while that kiosk streams. Older servers don't say.
     */
    data class Telemetry(val frame: TelemetryFrame, val fromPairedKiosk: Boolean = false) : WsInboundMessage
    data class SessionStateUpdate(val state: SharedSessionState) : WsInboundMessage
    data class WorkoutQueued(val workout: QueuedWorkoutPayload) : WsInboundMessage
    data class Safety(val event: SafetyEvent) : WsInboundMessage
    data class Handle(val event: HandleEvent) : WsInboundMessage
    /**
     * [command]: the command it answers, when the sender names it (the daemon does for
     * expect_accessory and for a refused load). [code]: why, when the sender gives one. [origin]:
     * `"server"` on a refusal `server-app` relays as the answer to its own Work-In rotation weight,
     * not to any client's send; `"other-client"` on one it relays to every client but the one whose
     * set_weight it answers; null when unmarked (this client's own, or unattributed).
     */
    data class ServerError(
        val message: String,
        val command: String? = null,
        val code: String? = null,
        val origin: String? = null
    ) : WsInboundMessage {
        /**
         * The daemon refused a set_weight or set_accessory sent with `require_disengaged`: the
         * weight was engaged (ENGAGED) or its motor board link was down (LINK_LOST) when it ran,
         * so nothing changed. No reply names the request it answers, and none comes on success.
         */
        val isLoadRefusal: Boolean
            get() = (code == LOAD_REFUSED_ENGAGED || code == LOAD_REFUSED_LINK_LOST) &&
                (command == "set_weight" || command == "set_accessory")
    }
    data class SetLogged(val setLog: SetLog, val newPr: Boolean, val totalVolume: Double) : WsInboundMessage
    data class PartnerRotated(val userId: String, val targetWeightLb: Double, val exerciseId: String) : WsInboundMessage
    data class MusicUpdated(val userId: String, val provider: String) : WsInboundMessage
    data object UsersUpdated : WsInboundMessage
    data class UserUpdated(val user: User) : WsInboundMessage
    data object TemplatesUpdated : WsInboundMessage
    data object ExercisesUpdated : WsInboundMessage
    data class DemoPipUpdated(val userId: String, val enabled: Boolean) : WsInboundMessage
    /** A lifter's Workout Screen layout changed on the server; the value itself comes with the next sync pull. */
    data class ScreenPrefsUpdated(val userId: String) : WsInboundMessage
    data class Unknown(val type: String) : WsInboundMessage
}

object WsMessageParser {
    fun parse(rawText: String): WsInboundMessage? {
        val obj = runCatching { SwonalJson.parseToJsonElement(rawText).jsonObject }.getOrNull()
            ?: return null
        val type = obj["type"]?.jsonPrimitive?.content ?: return null
        return runCatching {
            when (type) {
                "pong" -> WsInboundMessage.Pong
                "daemon_status" -> WsInboundMessage.DaemonStatus(
                    connected = obj["connected"]?.jsonPrimitive?.booleanOrNull ?: false
                )
                "telemetry" -> WsInboundMessage.Telemetry(
                    frame = SwonalJson.decodeFromJsonElement<TelemetryFrame>(obj),
                    fromPairedKiosk = (obj["source"] as? JsonPrimitive)?.contentOrNull == "kiosk"
                )
                "session_state" -> {
                    val stateEl = obj["state"] ?: return null
                    WsInboundMessage.SessionStateUpdate(
                        state = SwonalJson.decodeFromJsonElement<SharedSessionState>(stateEl)
                    )
                }
                "workout_queued" -> {
                    val workoutEl = obj["workout"] ?: return null
                    WsInboundMessage.WorkoutQueued(
                        workout = SwonalJson.decodeFromJsonElement<QueuedWorkoutPayload>(workoutEl)
                    )
                }
                "safety_event" -> WsInboundMessage.Safety(
                    event = SafetyEvent(
                        reason = obj["reason"]?.jsonPrimitive?.content ?: "SAFETY_CUTOUT",
                        delta = obj["delta"]?.jsonPrimitive?.doubleOrNull,
                        timestamp = obj["timestamp"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    )
                )
                "handle_event" -> WsInboundMessage.Handle(
                    event = HandleEvent(
                        action = obj["action"]?.jsonPrimitive?.content ?: "",
                        source = obj["source"]?.jsonPrimitive?.content ?: "ble",
                        timestamp = obj["timestamp"]?.jsonPrimitive?.doubleOrNull
                    )
                )
                "error" -> WsInboundMessage.ServerError(
                    message = obj["message"]?.jsonPrimitive?.content ?: "Unknown daemon error",
                    command = obj["command"]?.jsonPrimitive?.contentOrNull,
                    code = obj["code"]?.jsonPrimitive?.contentOrNull,
                    origin = obj["origin"]?.jsonPrimitive?.contentOrNull
                )
                "set_logged" -> {
                    val setLogEl = obj["setLog"] ?: return null
                    WsInboundMessage.SetLogged(
                        setLog = SwonalJson.decodeFromJsonElement<SetLog>(setLogEl),
                        newPr = obj["newPr"]?.jsonPrimitive?.booleanOrNull ?: false,
                        totalVolume = obj["totalVolume"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    )
                }
                "partner_rotated" -> WsInboundMessage.PartnerRotated(
                    userId = obj["userId"]?.jsonPrimitive?.content ?: "",
                    targetWeightLb = obj["targetWeightLb"]?.jsonPrimitive?.doubleOrNull ?: 25.0,
                    exerciseId = obj["exerciseId"]?.jsonPrimitive?.content ?: ""
                )
                "music_updated" -> WsInboundMessage.MusicUpdated(
                    userId = obj["userId"]?.jsonPrimitive?.content ?: "",
                    provider = obj["provider"]?.jsonPrimitive?.content ?: "spotify"
                )
                "users_updated" -> WsInboundMessage.UsersUpdated
                "user_updated" -> {
                    val userEl = obj["user"] ?: return WsInboundMessage.UsersUpdated
                    WsInboundMessage.UserUpdated(
                        user = SwonalJson.decodeFromJsonElement<User>(userEl)
                    )
                }
                "templates_updated" -> WsInboundMessage.TemplatesUpdated
                "exercises_updated" -> WsInboundMessage.ExercisesUpdated
                "demo_pip_updated" -> WsInboundMessage.DemoPipUpdated(
                    userId = obj["userId"]?.jsonPrimitive?.content ?: "",
                    enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
                )
                "screen_prefs_updated" -> WsInboundMessage.ScreenPrefsUpdated(
                    userId = obj["userId"]?.jsonPrimitive?.content ?: ""
                )
                else -> WsInboundMessage.Unknown(type)
            }
        }.getOrNull()
    }
}
