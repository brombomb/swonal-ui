package com.swonal.kiosk.model

import kotlin.math.ceil

/**
 * Phases of a timed set countdown (both off-Tonal and on-Tonal).
 *
 * - [IDLE]: Timed set is active on screen and ready to start.
 * - [COUNT_IN]: Short 8-second "GET READY" count-in for off-Tonal exercises (`8s` -> `1s`).
 * - [WORK]: Active work countdown (`targetSeconds` -> `1s`).
 * - [PAUSED]: Countdown paused with remaining time preserved (including safe pause when on-Tonal weight disengages early).
 * - [COMPLETED]: Work countdown reached `0s`.
 */
enum class TimedSetPhase {
    IDLE,
    COUNT_IN,
    WORK,
    PAUSED,
    COMPLETED
}

enum class TimedSetCue {
    NONE,
    TICK,
    FINAL
}

object TimedSetFormat {
    const val DEFAULT_COUNT_IN_SECONDS: Int = 8
    val FREE_LIFT_PRESETS_SECONDS: IntArray = intArrayOf(30, 45, 60, 90)

    /** Abbreviated seconds-only display (e.g., `30s`, `22s`, `8s`, `0s`). */
    fun formatSeconds(seconds: Int): String = "${seconds.coerceAtLeast(0)}s"

    /** True when the exercise is done off the Tonal (off-Tonal place or bodyweight attachment). */
    fun isOffTonalTimed(exercise: Exercise?): Boolean =
        OffTonal.isOffTonal(exercise) || exercise?.accessory.equals(Accessories.BODYWEIGHT, ignoreCase = true)

    /**
     * Resolves the active timed duration in seconds.
     * Inside a routine, only the current step's `targetSeconds` applies (rep-only steps never inherit
     * Free Lift timing). Outside a routine, `freeLiftTimedSeconds` applies.
     */
    fun resolveEffectiveTimedSeconds(
        stepTargetSeconds: Int?,
        inRoutine: Boolean,
        freeLiftTimedSeconds: Int?
    ): Int? = if (inRoutine) {
        stepTargetSeconds?.takeIf { it > 0 }
    } else {
        freeLiftTimedSeconds?.takeIf { it > 0 }
    }

    /** Cycles Free Lift timed duration: `null -> 30 -> 45 -> 60 -> 90 -> null`. */
    fun nextFreeLiftDuration(current: Int?): Int? {
        if (current == null) return FREE_LIFT_PRESETS_SECONDS[0]
        for (i in FREE_LIFT_PRESETS_SECONDS.indices) {
            if (FREE_LIFT_PRESETS_SECONDS[i] == current) {
                return if (i + 1 < FREE_LIFT_PRESETS_SECONDS.size) FREE_LIFT_PRESETS_SECONDS[i + 1] else null
            }
        }
        return null
    }

    /** Auto-log reps when a timed set completes: preserve entered/counted reps, otherwise default to 1. */
    fun resolveAutoLogReps(completedReps: Int): Int = if (completedReps > 0) completedReps else 1
}

data class TimedSetState(
    val phase: TimedSetPhase = TimedSetPhase.IDLE,
    val displaySeconds: Int? = null,
    val targetSeconds: Int? = null,
    val isOffTonal: Boolean = false,
    val progress: Float = 1f,
    val completedRunId: Long = 0L
) {
    val isActiveTimedSet: Boolean
        get() = targetSeconds != null && targetSeconds > 0

    fun formattedSeconds(): String? = displaySeconds?.let { TimedSetFormat.formatSeconds(it) }

    fun phaseLabel(weightEngaged: Boolean): String = when (phase) {
        TimedSetPhase.COUNT_IN -> "GET READY"
        TimedSetPhase.WORK -> "TIME LEFT"
        TimedSetPhase.PAUSED -> "PAUSED"
        TimedSetPhase.COMPLETED -> if (weightEngaged) "RELEASE" else "TIME UP"
        TimedSetPhase.IDLE -> if (isOffTonal) "TIMED SET" else "ENGAGE"
    }
}

data class TimedSetTickResult(
    val state: TimedSetState,
    val cue: TimedSetCue = TimedSetCue.NONE,
    val workCompletedAtMs: Long? = null
)

/**
 * Pure, deterministic state machine for timed sets across both off-Tonal and on-Tonal exercises.
 *
 * Hardware safety invariants:
 * - On-Tonal timed sets start automatically when `weightEnabled == true`, and safely pause if weight
 *   disengages early (never auto-re-engaging weight).
 * - Reaching `0s` never blocks `WEIGHT OFF` and never mutates motor state.
 */
class TimedSetController(
    private val defaultCountInSeconds: Int = TimedSetFormat.DEFAULT_COUNT_IN_SECONDS
) {
    private var ownerKey: Any? = null
    private var targetSeconds: Int? = null
    private var isOffTonal: Boolean = false
    private var phase: TimedSetPhase = TimedSetPhase.IDLE
    private var countInDeadlineMs: Long = 0L
    private var workDeadlineMs: Long = 0L
    private var pausedRemainingMs: Long = 0L
    private var completedAtMs: Long? = null
    private var lastCuedPhase: TimedSetPhase? = null
    private var lastCuedSecond: Int? = null
    private var manualStartedOnTonal: Boolean = false
    private var manualPaused: Boolean = false
    private var autoStartSuppressed: Boolean = false
    private var completedRunId: Long = 0L

    fun currentPhase(): TimedSetPhase = phase
    fun completedTimestampMs(): Long? = completedAtMs

    fun reset(suppressAutoStart: Boolean = false) {
        phase = TimedSetPhase.IDLE
        countInDeadlineMs = 0L
        workDeadlineMs = 0L
        pausedRemainingMs = 0L
        completedAtMs = null
        lastCuedPhase = null
        lastCuedSecond = null
        manualStartedOnTonal = false
        manualPaused = false
        autoStartSuppressed = suppressAutoStart
    }

    fun syncContext(ownerKey: Any?, targetSeconds: Int?, isOffTonal: Boolean, blocked: Boolean) {
        val validDuration = targetSeconds?.takeIf { it > 0 }
        if (blocked || validDuration == null || ownerKey != this.ownerKey || validDuration != this.targetSeconds || isOffTonal != this.isOffTonal) {
            this.ownerKey = ownerKey
            this.targetSeconds = validDuration
            this.isOffTonal = isOffTonal
            reset(suppressAutoStart = false)
        }
    }

    fun startOrToggle(nowMs: Long, useCountInForOffTonal: Boolean = true): TimedSetTickResult {
        val duration = targetSeconds ?: return TimedSetTickResult(snapshot(nowMs))
        when (phase) {
            TimedSetPhase.IDLE, TimedSetPhase.COMPLETED -> {
                completedAtMs = null
                pausedRemainingMs = 0L
                lastCuedPhase = null
                lastCuedSecond = null
                autoStartSuppressed = false
                if (isOffTonal && useCountInForOffTonal && defaultCountInSeconds > 0) {
                    phase = TimedSetPhase.COUNT_IN
                    countInDeadlineMs = nowMs + defaultCountInSeconds * 1000L
                    manualStartedOnTonal = false
                    manualPaused = false
                } else {
                    phase = TimedSetPhase.WORK
                    workDeadlineMs = nowMs + duration * 1000L
                    manualStartedOnTonal = !isOffTonal
                    manualPaused = false
                }
            }
            TimedSetPhase.COUNT_IN -> {
                // Tapping primary action during count-in skips straight into work countdown with start cue.
                return skipCountIn(nowMs)
            }
            TimedSetPhase.WORK -> {
                val remMs = workDeadlineMs - nowMs
                if (remMs <= 0L) {
                    val finishedAtMs = workDeadlineMs
                    phase = TimedSetPhase.COMPLETED
                    workDeadlineMs = 0L
                    pausedRemainingMs = 0L
                    completedAtMs = finishedAtMs
                    completedRunId += 1L
                    manualStartedOnTonal = false
                    manualPaused = false
                    lastCuedPhase = TimedSetPhase.WORK
                    lastCuedSecond = 0
                    return TimedSetTickResult(
                        state = snapshot(nowMs),
                        cue = TimedSetCue.FINAL,
                        workCompletedAtMs = finishedAtMs
                    )
                }
                pausedRemainingMs = remMs
                workDeadlineMs = 0L
                phase = TimedSetPhase.PAUSED
                manualStartedOnTonal = false
                manualPaused = true
            }
            TimedSetPhase.PAUSED -> {
                val remMs = if (pausedRemainingMs > 0L) pausedRemainingMs else duration * 1000L
                workDeadlineMs = nowMs + remMs
                pausedRemainingMs = 0L
                phase = TimedSetPhase.WORK
                manualStartedOnTonal = !isOffTonal
                manualPaused = false
                autoStartSuppressed = false
            }
        }
        return TimedSetTickResult(snapshot(nowMs))
    }

    fun skipCountIn(nowMs: Long): TimedSetTickResult {
        val duration = targetSeconds ?: return TimedSetTickResult(snapshot(nowMs))
        if (phase != TimedSetPhase.COUNT_IN) return TimedSetTickResult(snapshot(nowMs))
        phase = TimedSetPhase.WORK
        workDeadlineMs = nowMs + duration * 1000L
        countInDeadlineMs = 0L
        lastCuedPhase = null
        lastCuedSecond = null
        manualStartedOnTonal = false
        manualPaused = false
        autoStartSuppressed = false
        return TimedSetTickResult(snapshot(nowMs), cue = TimedSetCue.FINAL)
    }

    fun tick(
        nowMs: Long,
        weightEnabled: Boolean,
        hardwareConnected: Boolean,
        resting: Boolean,
        blocked: Boolean,
        autoStartOffTonal: Boolean = false
    ): TimedSetTickResult {
        val duration = targetSeconds
        if (blocked || duration == null) {
            return TimedSetTickResult(snapshot(nowMs))
        }

        if (isOffTonal) {
            if (resting) {
                if (phase == TimedSetPhase.COUNT_IN) {
                    phase = TimedSetPhase.IDLE
                    countInDeadlineMs = 0L
                    lastCuedPhase = null
                    lastCuedSecond = null
                }
            } else if (
                autoStartOffTonal &&
                phase == TimedSetPhase.IDLE &&
                !weightEnabled &&
                !manualPaused &&
                !autoStartSuppressed
            ) {
                completedAtMs = null
                pausedRemainingMs = 0L
                lastCuedPhase = null
                lastCuedSecond = null
                if (defaultCountInSeconds > 0) {
                    phase = TimedSetPhase.COUNT_IN
                    countInDeadlineMs = nowMs + defaultCountInSeconds * 1000L
                } else {
                    phase = TimedSetPhase.WORK
                    workDeadlineMs = nowMs + duration * 1000L
                }
            }
        } else {
            // On-Tonal automatic start on weight engage, and safe pause on early weight disengage.
            if (weightEnabled && hardwareConnected && !resting) {
                if (phase == TimedSetPhase.IDLE) {
                    phase = TimedSetPhase.WORK
                    workDeadlineMs = nowMs + duration * 1000L
                    pausedRemainingMs = 0L
                    completedAtMs = null
                    lastCuedPhase = null
                    lastCuedSecond = null
                    manualStartedOnTonal = false
                    manualPaused = false
                } else if (phase == TimedSetPhase.WORK) {
                    manualStartedOnTonal = false
                } else if (phase == TimedSetPhase.PAUSED && pausedRemainingMs > 0L && !manualPaused) {
                    phase = TimedSetPhase.WORK
                    workDeadlineMs = nowMs + pausedRemainingMs
                    pausedRemainingMs = 0L
                    manualStartedOnTonal = false
                    manualPaused = false
                }
            } else if (!weightEnabled && phase == TimedSetPhase.WORK && !manualStartedOnTonal) {
                // Safe pause on early disengage: never auto-re-engage weight.
                val remMs = workDeadlineMs - nowMs
                if (remMs > 0L) {
                    pausedRemainingMs = remMs
                    workDeadlineMs = 0L
                    phase = TimedSetPhase.PAUSED
                    manualPaused = false
                }
            }
        }

        var cue = TimedSetCue.NONE
        if (phase == TimedSetPhase.COUNT_IN) {
            val remSec = ceil((countInDeadlineMs - nowMs) / 1000.0).toInt().coerceAtLeast(0)
            if (remSec <= 0) {
                phase = TimedSetPhase.WORK
                workDeadlineMs = nowMs + duration * 1000L
                countInDeadlineMs = 0L
                lastCuedPhase = TimedSetPhase.COUNT_IN
                lastCuedSecond = 0
                cue = TimedSetCue.FINAL
            } else if (remSec in 1..3 && (lastCuedPhase != TimedSetPhase.COUNT_IN || lastCuedSecond != remSec)) {
                lastCuedPhase = TimedSetPhase.COUNT_IN
                lastCuedSecond = remSec
                cue = TimedSetCue.TICK
            }
        } else if (phase == TimedSetPhase.WORK) {
            val remSec = ceil((workDeadlineMs - nowMs) / 1000.0).toInt().coerceAtLeast(0)
            if (remSec <= 0) {
                val finishedAtMs = workDeadlineMs
                phase = TimedSetPhase.COMPLETED
                workDeadlineMs = 0L
                pausedRemainingMs = 0L
                completedAtMs = finishedAtMs
                completedRunId += 1L
                manualStartedOnTonal = false
                manualPaused = false
                lastCuedPhase = TimedSetPhase.WORK
                lastCuedSecond = 0
                cue = TimedSetCue.FINAL
            } else if (remSec in 1..3 && (lastCuedPhase != TimedSetPhase.WORK || lastCuedSecond != remSec)) {
                lastCuedPhase = TimedSetPhase.WORK
                lastCuedSecond = remSec
                cue = TimedSetCue.TICK
            }
        }

        return TimedSetTickResult(
            state = snapshot(nowMs),
            cue = cue,
            workCompletedAtMs = if (phase == TimedSetPhase.COMPLETED) completedAtMs else null
        )
    }

    fun snapshot(nowMs: Long): TimedSetState {
        val duration = targetSeconds ?: return TimedSetState()
        return when (phase) {
            TimedSetPhase.IDLE -> TimedSetState(
                phase = TimedSetPhase.IDLE,
                displaySeconds = duration,
                targetSeconds = duration,
                isOffTonal = isOffTonal,
                progress = 1f
            )
            TimedSetPhase.COUNT_IN -> {
                val remMs = (countInDeadlineMs - nowMs).coerceAtLeast(0L)
                val remSec = ceil(remMs / 1000.0).toInt().coerceAtLeast(1)
                val totalMs = (defaultCountInSeconds.coerceAtLeast(1)) * 1000f
                TimedSetState(
                    phase = TimedSetPhase.COUNT_IN,
                    displaySeconds = remSec,
                    targetSeconds = duration,
                    isOffTonal = isOffTonal,
                    progress = (remMs / totalMs).coerceIn(0f, 1f)
                )
            }
            TimedSetPhase.WORK -> {
                val remMs = (workDeadlineMs - nowMs).coerceAtLeast(0L)
                val remSec = ceil(remMs / 1000.0).toInt().coerceAtLeast(0)
                val totalMs = duration * 1000f
                TimedSetState(
                    phase = TimedSetPhase.WORK,
                    displaySeconds = remSec,
                    targetSeconds = duration,
                    isOffTonal = isOffTonal,
                    progress = (remMs / totalMs).coerceIn(0f, 1f)
                )
            }
            TimedSetPhase.PAUSED -> {
                val remSec = ceil(pausedRemainingMs / 1000.0).toInt().coerceAtLeast(1)
                val totalMs = duration * 1000f
                TimedSetState(
                    phase = TimedSetPhase.PAUSED,
                    displaySeconds = remSec,
                    targetSeconds = duration,
                    isOffTonal = isOffTonal,
                    progress = (pausedRemainingMs / totalMs).coerceIn(0f, 1f)
                )
            }
            TimedSetPhase.COMPLETED -> TimedSetState(
                phase = TimedSetPhase.COMPLETED,
                displaySeconds = 0,
                targetSeconds = duration,
                isOffTonal = isOffTonal,
                progress = 0f,
                completedRunId = completedRunId
            )
        }
    }
}
