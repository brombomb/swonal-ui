/**
 * Which sound a counted rep plays, so the lifter can hear where they are in a routine set without
 * looking at the screen (as on a stock Tonal). Mirrors the kiosk's `RepCuePolicy.kt`.
 *
 * - `rep`: the usual short beep.
 * - `closing_in`: the `CLOSING_IN_REPS` reps before the target rep, a slightly higher beep. With the
 *   target rep they are the set's "last 3 reps".
 * - `target_reached`: the rep that reaches the step's target, a distinct rising double beep.
 *
 * Reaching the target does not end the set: reps past it keep counting and are logged with the set
 * when the weight turns off (a lifter may add reps on purpose, e.g. to say the weight was too easy).
 * They play the plain `rep` beep. The set-complete chime belongs to the set being logged, not to the
 * target, so it never sounds like "stop".
 *
 * Only a routine step has a target; Free Lift (no target) always plays `rep`. With a target of 3 or
 * less every rep before the last is `closing_in` (target 1: the only rep is `target_reached`).
 *
 * The count is the set's held count (`SetRepTracker.setReps`), the number shown next to "/ target"
 * and the one the weight-off auto-log compares with the target. The V1 board can report two reps in
 * one frame (its first rep comes late: 0 then 2); reaching the target that way still plays
 * `target_reached`.
 */
export type RepCue = 'rep' | 'closing_in' | 'target_reached';

/** Reps before the target rep that play `closing_in`: with it, the last 3 reps. */
export const CLOSING_IN_REPS = 2;

/**
 * How long after the weight-off cue starts an end-of-set chime (set complete, PR) may start: the
 * weight-off cue lasts about 0.25 s, and the two played together blur into one sound.
 */
export const WEIGHT_OFF_CUE_GAP_MS = 350;

/**
 * @param previousReps the set's count before this rep (0 when this frame started a new set).
 * @param setReps the set's count after it.
 * @param targetReps the routine step's target, or null/undefined with no target (Free Lift).
 */
export function repCueFor(previousReps: number, setReps: number, targetReps: number | null | undefined): RepCue {
  if (targetReps == null || !Number.isFinite(targetReps) || targetReps < 1 || setReps < 1) return 'rep';
  if (setReps >= targetReps) return previousReps < targetReps ? 'target_reached' : 'rep';
  if (setReps >= targetReps - CLOSING_IN_REPS) return 'closing_in';
  return 'rep';
}

/** A set a log just used up: its set key (`setKeyOf`) and the `SetRepTracker.generation` the log started. */
export interface LoggedSetMark {
  setKey: string;
  generation: number;
}

/**
 * The target the rep cues count toward: the routine step's (`stepTarget`, null in Free Lift), except
 * while the count is still the one a log of that step's set started (`logged`: same set key and
 * generation). Reps counted then, before the routine advances, are not for the logged set. Any new
 * set (step, exercise or lifter change, another reset) ends that. Mirrors the kiosk's
 * `SwonalRepository.repCueTarget`.
 */
export function repCueTarget(
  stepTarget: number | null | undefined,
  logged: LoggedSetMark | null,
  setKey: string,
  generation: number
): number | null {
  if (stepTarget == null) return null;
  if (logged && logged.setKey === setKey && logged.generation === generation) return null;
  return stepTarget;
}

/**
 * How long an end-of-set chime about to play at `nowMs` should wait so it starts
 * `WEIGHT_OFF_CUE_GAP_MS` after the weight-off cue that played at `weightOffCueAtMs` (same clock;
 * null = never). 0 when that cue is long over.
 */
export function endOfSetCueDelayMs(nowMs: number, weightOffCueAtMs: number | null): number {
  if (weightOffCueAtMs == null) return 0;
  const since = nowMs - weightOffCueAtMs;
  return Math.min(WEIGHT_OFF_CUE_GAP_MS, Math.max(0, WEIGHT_OFF_CUE_GAP_MS - since));
}
