import type { Exercise, RoutineStep } from '../types';
import { isOffTonal } from './motorCommands';

export const DEFAULT_COUNT_IN_SECONDS = 8;
export const FREE_LIFT_TIMED_PRESETS = [30, 45, 60, 90] as const;

export type TimedSetPhase = 'idle' | 'count_in' | 'work' | 'paused' | 'completed';
export type TimedSetCue = 'none' | 'tick' | 'final';

export interface TimedSetSnapshot {
  phase: TimedSetPhase;
  displaySeconds: number | null;
  targetSeconds: number | null;
  isOffTonal: boolean;
  progress: number;
  isActiveTimedSet: boolean;
  completedRunId: number;
}

export interface TimedSetTickResult {
  state: TimedSetSnapshot;
  cue: TimedSetCue;
  workCompletedNow: boolean;
}

/** Abbreviated seconds-only display (e.g. `30s`, `22s`, `8s`, `0s`). */
export function formatTimedSeconds(seconds: number): string {
  const clamped = Number.isFinite(seconds) ? Math.max(0, Math.round(seconds)) : 0;
  return `${clamped}s`;
}

/** Cycles Free Lift timed duration: `null -> 30 -> 45 -> 60 -> 90 -> null`. */
export function nextFreeLiftTimedDuration(current: number | null): number | null {
  if (current == null) return FREE_LIFT_TIMED_PRESETS[0];
  const idx = FREE_LIFT_TIMED_PRESETS.indexOf(current as (typeof FREE_LIFT_TIMED_PRESETS)[number]);
  if (idx >= 0 && idx + 1 < FREE_LIFT_TIMED_PRESETS.length) {
    return FREE_LIFT_TIMED_PRESETS[idx + 1];
  }
  return null;
}

/** True when the exercise is done off the Tonal (off-Tonal place or bodyweight attachment). */
export function isOffTonalTimedExercise(
  exercise: Pick<Exercise, 'place' | 'accessory'> | null | undefined,
): boolean {
  if (!exercise) return false;
  return isOffTonal(exercise) || exercise.accessory?.toUpperCase() === 'BODYWEIGHT';
}

/**
 * Resolves the active timed duration in seconds.
 * Inside a routine, only the current step's `targetSeconds` applies (rep-only steps never inherit
 * Free Lift timing). Outside a routine, `freeLiftTimedSeconds` applies.
 */
export function resolveEffectiveTimedSeconds(
  currentStep: Pick<RoutineStep, 'targetSeconds'> | null | undefined,
  freeLiftTimedSeconds: number | null,
): number {
  if (currentStep != null) {
    const stepSec = currentStep.targetSeconds;
    return stepSec != null && stepSec > 0 ? Math.round(stepSec) : 0;
  }
  return freeLiftTimedSeconds != null && freeLiftTimedSeconds > 0 ? Math.round(freeLiftTimedSeconds) : 0;
}

/** Auto-log reps when a timed set completes: preserve entered/counted reps, otherwise default to 1. */
export function resolveTimedAutoLogReps(completedReps: number): number {
  return completedReps > 0 ? Math.round(completedReps) : 1;
}

export function timedPhaseLabel(
  phase: TimedSetPhase,
  offTonal: boolean,
  weightEngaged: boolean,
): string {
  switch (phase) {
    case 'count_in':
      return 'GET READY';
    case 'work':
      return 'TIME LEFT';
    case 'paused':
      return 'PAUSED';
    case 'completed':
      return weightEngaged ? 'RELEASE' : 'TIME UP';
    case 'idle':
    default:
      return offTonal ? 'TIMED SET' : 'ENGAGE';
  }
}

/**
 * Pure, deterministic state machine for timed sets across both off-Tonal and on-Tonal exercises.
 *
 * - Off-Tonal: 8-second count-in (`8s` -> `1s`, "GET READY") -> work countdown -> completion.
 * - On-Tonal: waits for `weightEnabled === true` -> work countdown -> safe pause on early disengage
 *   (never auto-re-engages weight; never obstructs WEIGHT OFF).
 */
export class TimedSetMachine {
  private readonly defaultCountInSeconds: number;
  private ownerKey: string | null = null;
  private targetSeconds: number | null = null;
  private offTonal = false;
  private phase: TimedSetPhase = 'idle';
  private countInDeadlineMs = 0;
  private workDeadlineMs = 0;
  private pausedRemainingMs = 0;
  private lastCuedPhase: TimedSetPhase | null = null;
  private lastCuedSecond: number | null = null;
  private manualStartedOnTonal = false;
  private manualPaused = false;
  private autoStartSuppressed = false;
  private completedRunId = 0;

  constructor(defaultCountInSeconds = DEFAULT_COUNT_IN_SECONDS) {
    this.defaultCountInSeconds = defaultCountInSeconds;
  }

  reset(suppressAutoStart = false): void {
    this.phase = 'idle';
    this.countInDeadlineMs = 0;
    this.workDeadlineMs = 0;
    this.pausedRemainingMs = 0;
    this.lastCuedPhase = null;
    this.lastCuedSecond = null;
    this.manualStartedOnTonal = false;
    this.manualPaused = false;
    this.autoStartSuppressed = suppressAutoStart;
  }

  syncContext(ownerKey: string | null, targetSeconds: number | null, offTonal: boolean, blocked = false): void {
    const validDuration = targetSeconds != null && targetSeconds > 0 ? Math.round(targetSeconds) : null;
    if (
      blocked ||
      validDuration == null ||
      ownerKey !== this.ownerKey ||
      validDuration !== this.targetSeconds ||
      offTonal !== this.offTonal
    ) {
      this.ownerKey = ownerKey;
      this.targetSeconds = validDuration;
      this.offTonal = offTonal;
      this.reset(false);
    }
  }

  startOrToggle(nowMs: number, useCountInForOffTonal = true): TimedSetTickResult {
    const duration = this.targetSeconds;
    if (duration == null) return { state: this.snapshot(nowMs), cue: 'none', workCompletedNow: false };

    if (this.phase === 'idle' || this.phase === 'completed') {
      this.pausedRemainingMs = 0;
      this.lastCuedPhase = null;
      this.lastCuedSecond = null;
      this.autoStartSuppressed = false;
      if (this.offTonal && useCountInForOffTonal && this.defaultCountInSeconds > 0) {
        this.phase = 'count_in';
        this.countInDeadlineMs = nowMs + this.defaultCountInSeconds * 1000;
        this.manualStartedOnTonal = false;
        this.manualPaused = false;
      } else {
        this.phase = 'work';
        this.workDeadlineMs = nowMs + duration * 1000;
        this.manualStartedOnTonal = !this.offTonal;
        this.manualPaused = false;
      }
    } else if (this.phase === 'count_in') {
      // Primary action during count-in skips straight to work countdown with start cue.
      return this.skipCountIn(nowMs);
    } else if (this.phase === 'work') {
      const remMs = this.workDeadlineMs - nowMs;
      if (remMs <= 0) {
        this.phase = 'completed';
        this.workDeadlineMs = 0;
        this.pausedRemainingMs = 0;
        this.completedRunId += 1;
        this.manualStartedOnTonal = false;
        this.manualPaused = false;
        this.lastCuedPhase = 'work';
        this.lastCuedSecond = 0;
        return { state: this.snapshot(nowMs), cue: 'final', workCompletedNow: true };
      }
      this.pausedRemainingMs = remMs;
      this.workDeadlineMs = 0;
      this.phase = 'paused';
      this.manualStartedOnTonal = false;
      this.manualPaused = true;
    } else if (this.phase === 'paused') {
      const remMs = this.pausedRemainingMs > 0 ? this.pausedRemainingMs : duration * 1000;
      this.workDeadlineMs = nowMs + remMs;
      this.pausedRemainingMs = 0;
      this.phase = 'work';
      this.manualStartedOnTonal = !this.offTonal;
      this.manualPaused = false;
      this.autoStartSuppressed = false;
    }

    return { state: this.snapshot(nowMs), cue: 'none', workCompletedNow: false };
  }

  skipCountIn(nowMs: number): TimedSetTickResult {
    const duration = this.targetSeconds;
    if (duration == null || this.phase !== 'count_in') {
      return { state: this.snapshot(nowMs), cue: 'none', workCompletedNow: false };
    }
    this.phase = 'work';
    this.workDeadlineMs = nowMs + duration * 1000;
    this.countInDeadlineMs = 0;
    this.lastCuedPhase = null;
    this.lastCuedSecond = null;
    this.manualStartedOnTonal = false;
    this.manualPaused = false;
    this.autoStartSuppressed = false;
    return { state: this.snapshot(nowMs), cue: 'final', workCompletedNow: false };
  }

  tick(
    nowMs: number,
    options: {
      weightEnabled: boolean;
      hardwareConnected: boolean;
      resting: boolean;
      blocked?: boolean;
      autoStartOffTonal?: boolean;
    },
  ): TimedSetTickResult {
    const duration = this.targetSeconds;
    if (options.blocked || duration == null) {
      return { state: this.snapshot(nowMs), cue: 'none', workCompletedNow: false };
    }

    if (this.offTonal) {
      if (options.resting) {
        if (this.phase === 'count_in') {
          this.phase = 'idle';
          this.countInDeadlineMs = 0;
          this.lastCuedPhase = null;
          this.lastCuedSecond = null;
        }
      } else if (
        options.autoStartOffTonal &&
        this.phase === 'idle' &&
        !options.weightEnabled &&
        !this.manualPaused &&
        !this.autoStartSuppressed
      ) {
        this.pausedRemainingMs = 0;
        this.lastCuedPhase = null;
        this.lastCuedSecond = null;
        if (this.defaultCountInSeconds > 0) {
          this.phase = 'count_in';
          this.countInDeadlineMs = nowMs + this.defaultCountInSeconds * 1000;
        } else {
          this.phase = 'work';
          this.workDeadlineMs = nowMs + duration * 1000;
        }
      }
    } else {
      if (options.weightEnabled && options.hardwareConnected && !options.resting) {
        if (this.phase === 'idle') {
          this.phase = 'work';
          this.workDeadlineMs = nowMs + duration * 1000;
          this.pausedRemainingMs = 0;
          this.lastCuedPhase = null;
          this.lastCuedSecond = null;
          this.manualStartedOnTonal = false;
          this.manualPaused = false;
        } else if (this.phase === 'work') {
          this.manualStartedOnTonal = false;
        } else if (this.phase === 'paused' && this.pausedRemainingMs > 0 && !this.manualPaused) {
          this.phase = 'work';
          this.workDeadlineMs = nowMs + this.pausedRemainingMs;
          this.pausedRemainingMs = 0;
          this.manualStartedOnTonal = false;
          this.manualPaused = false;
        }
      } else if (!options.weightEnabled && this.phase === 'work' && !this.manualStartedOnTonal) {
        const remMs = this.workDeadlineMs - nowMs;
        if (remMs > 0) {
          this.pausedRemainingMs = remMs;
          this.workDeadlineMs = 0;
          this.phase = 'paused';
          this.manualPaused = false;
        }
      }
    }

    let cue: TimedSetCue = 'none';
    let workCompletedNow = false;

    if (this.phase === 'count_in') {
      const remSec = Math.max(0, Math.ceil((this.countInDeadlineMs - nowMs) / 1000));
      if (remSec <= 0) {
        this.phase = 'work';
        this.workDeadlineMs = nowMs + duration * 1000;
        this.countInDeadlineMs = 0;
        this.lastCuedPhase = 'count_in';
        this.lastCuedSecond = 0;
        cue = 'final';
      } else if (remSec >= 1 && remSec <= 3 && (this.lastCuedPhase !== 'count_in' || this.lastCuedSecond !== remSec)) {
        this.lastCuedPhase = 'count_in';
        this.lastCuedSecond = remSec;
        cue = 'tick';
      }
    } else if (this.phase === 'work') {
      const remSec = Math.max(0, Math.ceil((this.workDeadlineMs - nowMs) / 1000));
      if (remSec <= 0) {
        this.phase = 'completed';
        this.workDeadlineMs = 0;
        this.pausedRemainingMs = 0;
        this.completedRunId += 1;
        this.manualStartedOnTonal = false;
        this.manualPaused = false;
        this.lastCuedPhase = 'work';
        this.lastCuedSecond = 0;
        cue = 'final';
        workCompletedNow = true;
      } else if (remSec >= 1 && remSec <= 3 && (this.lastCuedPhase !== 'work' || this.lastCuedSecond !== remSec)) {
        this.lastCuedPhase = 'work';
        this.lastCuedSecond = remSec;
        cue = 'tick';
      }
    }

    return { state: this.snapshot(nowMs), cue, workCompletedNow };
  }

  snapshot(nowMs: number): TimedSetSnapshot {
    const duration = this.targetSeconds;
    if (duration == null) {
      return {
        phase: 'idle',
        displaySeconds: null,
        targetSeconds: null,
        isOffTonal: this.offTonal,
        progress: 1,
        isActiveTimedSet: false,
        completedRunId: 0,
      };
    }

    switch (this.phase) {
      case 'idle':
        return {
          phase: 'idle',
          displaySeconds: duration,
          targetSeconds: duration,
          isOffTonal: this.offTonal,
          progress: 1,
          isActiveTimedSet: true,
          completedRunId: 0,
        };
      case 'count_in': {
        const remMs = Math.max(0, this.countInDeadlineMs - nowMs);
        const remSec = Math.max(1, Math.ceil(remMs / 1000));
        const totalMs = Math.max(1, this.defaultCountInSeconds) * 1000;
        return {
          phase: 'count_in',
          displaySeconds: remSec,
          targetSeconds: duration,
          isOffTonal: this.offTonal,
          progress: Math.max(0, Math.min(1, remMs / totalMs)),
          isActiveTimedSet: true,
          completedRunId: 0,
        };
      }
      case 'work': {
        const remMs = Math.max(0, this.workDeadlineMs - nowMs);
        const remSec = Math.max(0, Math.ceil(remMs / 1000));
        const totalMs = duration * 1000;
        return {
          phase: 'work',
          displaySeconds: remSec,
          targetSeconds: duration,
          isOffTonal: this.offTonal,
          progress: Math.max(0, Math.min(1, remMs / totalMs)),
          isActiveTimedSet: true,
          completedRunId: 0,
        };
      }
      case 'paused': {
        const remSec = Math.max(1, Math.ceil(this.pausedRemainingMs / 1000));
        const totalMs = duration * 1000;
        return {
          phase: 'paused',
          displaySeconds: remSec,
          targetSeconds: duration,
          isOffTonal: this.offTonal,
          progress: Math.max(0, Math.min(1, this.pausedRemainingMs / totalMs)),
          isActiveTimedSet: true,
          completedRunId: 0,
        };
      }
      case 'completed':
        return {
          phase: 'completed',
          displaySeconds: 0,
          targetSeconds: duration,
          isOffTonal: this.offTonal,
          progress: 0,
          isActiveTimedSet: true,
          completedRunId: this.completedRunId,
        };
    }
  }
}
