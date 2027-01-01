import type { Exercise, SessionPrHit } from '../types';
import { isOffTonal } from './motorCommands';
import { sidesOf } from './sidesLabel';

/**
 * How many reps a "Complete & Log Set" stores (upstream issue #16).
 *
 * A set used to fall back to the step's target reps (or 10 in Free Lift) when the rep counter
 * read 0, so an accidental tap stored a fake set and could show "NEW PR!". Now a 0 count with
 * no explicit rep count asks the user instead. Mirrors the kiosk's `SetRepsPolicy.kt`.
 */

/** Default suggestion in Free Lift, where there is no target. */
export const FREE_LIFT_DEFAULT_REPS = 10;

/** Same upper bound the sets API accepts. */
export const MAX_LOGGED_REPS = 500;

/**
 * Outcome of a log attempt, so callers only say "Logged set!" when it was. `set_changed`: a
 * "No reps counted" entry was not logged because its set is no longer the current one.
 */
export type LogSetResult = 'logged' | 'needs_reps' | 'not_logged' | 'set_changed';

/** A pending "No reps counted" prompt; `rpe` carries the companion's RPE through to the log. */
export interface RepConfirmRequest {
  suggestedReps: number;
  rpe: number | null;
  /** The set (`setKeyOf`) that opened the prompt; the entered count is only logged for it. */
  setKey: string;
  /** The workout session it opened in; null before a Free Lift's first set (logging creates one). */
  sessionId: string | null;
  /** `SetRepTracker.generation` when it opened: any set boundary since then invalidates it. */
  generation: number;
  /**
   * The client's workout sequence when it opened (moves on a routine start or step, an exercise
   * pick or a finish, at once, before the tracker resets): any change since then invalidates it.
   */
  workoutSeq: number;
}

/** What the client acts on from a stored set's POST /sets response. */
export interface LoggedSetOutcome {
  newPr: boolean;
  /**
   * The server rotated to the partner (also when it sent no weight for it because a newer pick or
   * rotation overtook it: `partnerRotationSuperseded`), Work-In is on but this set made no rotation
   * (`partnerTurnHeld`: e.g. another client's log of the same set rotated first), or that can't be
   * ruled out (the body was unreadable): the attachment and weight for the next step are then not sent.
   */
  partnerRotation: boolean;
}

/**
 * Reads a 2xx POST /sets body. The set is stored by then, so an unreadable body (`null`, e.g. the
 * connection dropped mid-body) still counts as logged: no PR banner, and the conservative
 * partner-rotation branch, since a rotation can't be ruled out.
 */
export function loggedSetOutcome(body: unknown): LoggedSetOutcome {
  if (body === null || typeof body !== 'object') return { newPr: false, partnerRotation: true };
  const b = body as {
    newPr?: unknown;
    partnerRotation?: unknown;
    partnerRotationSuperseded?: unknown;
    partnerTurnHeld?: unknown;
  };
  return {
    newPr: b.newPr === true,
    partnerRotation:
      b.partnerRotation != null || b.partnerRotationSuperseded === true || b.partnerTurnHeld === true,
  };
}

/**
 * Whether a logged set may still advance or finish the routine it was logged in. Not when another
 * workout started on this client meanwhile (`routineSeq` moved on), nor when the shared session is
 * now another workout (replaced here or by another client): finishing would send weight off and
 * skip rest to the machine and complete the old session, which clears the newer one on the server.
 * No shared session (not reported yet, or completed elsewhere) doesn't stop it.
 */
export function isRoutineStillCurrent(
  routineSeq: number,
  currentSeq: number,
  loggedSessionId: string,
  sharedSessionId: string | null | undefined
): boolean {
  if (routineSeq !== currentSeq) return false;
  return !sharedSessionId || sharedSessionId === loggedSessionId;
}

/** Where `singleFlight` keeps the call in flight and the set it is for (a React ref fits). */
export interface InFlightSlot<T> {
  current: { key: string; promise: Promise<T> } | null;
}

/**
 * The set a "complete set" is for: the set key plus the tracker generation and the workout sequence
 * when it was asked (what the log's `setLogGuard` checks).
 */
export function setLogKey(setKey: string, generation: number, workoutSeq: number): string {
  return `${setKey}#${generation}#${workoutSeq}`;
}

/**
 * Runs `run` unless a call for the same `key` is still in flight through `slot`; then it returns
 * that call's promise instead. A second "complete set" (Send, Enter or voice) for a set that is
 * still being logged would otherwise post it again: the held count is only reset once the POST
 * returns. Both callers get what the one log did. A call for another key (the next set, once the
 * first log reset the count) runs on its own, even while the earlier call finishes. Only the call
 * that holds the slot frees it when it settles.
 */
export function singleFlight<T>(slot: InFlightSlot<T>, key: string, run: () => T | Promise<T>): Promise<T> {
  if (slot.current && slot.current.key === key) return slot.current.promise;
  let started: Promise<T>;
  try {
    started = Promise.resolve(run());
  } catch (err) {
    started = Promise.reject(err);
  }
  const tracked: Promise<T> = started.finally(() => {
    if (slot.current?.promise === tracked) slot.current = null;
  });
  slot.current = { key, promise: tracked };
  return tracked;
}

/**
 * Whether an open "No reps counted" prompt still belongs to the current set. Another client can
 * change the user or exercise, log the set, or finish the workout while it is open; the count must
 * not be logged twice, for the new set or into a new session. `currentGeneration` is read from the
 * tracker at confirm time: it changes synchronously when a set ends, before React re-renders the
 * closed prompt.
 */
export function isRepConfirmForSet(
  request: RepConfirmRequest | null,
  currentSetKey: string,
  currentSessionId: string | null | undefined,
  currentGeneration: number
): boolean {
  if (request === null || request.setKey !== currentSetKey) return false;
  if (request.generation !== currentGeneration) return false;
  return request.sessionId === null || request.sessionId === currentSessionId;
}

/**
 * The set a log is for, fixed when the log starts: the set that opened the "No reps counted"
 * prompt (`expected`), or, for any other log (a tap, voice, auto-log), the set current at that
 * moment. Returns whether that set is still current, so a log checks it after each request and
 * before the write. It ends at any set boundary: the tracker's generation (another client logged
 * it, a workout ended or was replaced, user/step/exercise changed) or this client's workout
 * sequence, which moves at once when a routine starts or steps, an exercise is picked or the
 * workout is finished, while the tracker only resets once e.g. the routine's session request
 * returns. A Free Lift's own session appearing is not a boundary, so a normal first set still logs.
 */
export function setLogGuard(
  tracker: { readonly generation: number },
  workoutSeq: { readonly current: number },
  expected?: { generation: number; workoutSeq: number }
): () => boolean {
  const generation = expected?.generation ?? tracker.generation;
  const seq = expected?.workoutSeq ?? workoutSeq.current;
  return () => tracker.generation === generation && workoutSeq.current === seq;
}

/**
 * The count a log was taken from: whether the rep tracker has not been reset since ([tracker]'s generation, or the
 * prompt's [expected] one). Unlike `setLogGuard` it ignores the workout seq: a seq bump that keeps the set's key
 * (an exercise re-picked, a one-exercise Free Lift's Next) doesn't reset the tracker, so the logged reps are still
 * the ones counted and must still be cleared.
 */
export function repCountGuard(
  tracker: { readonly generation: number },
  expected?: { generation: number }
): () => boolean {
  const generation = expected?.generation ?? tracker.generation;
  return () => tracker.generation === generation;
}

/**
 * Once a log's write is stored: starts the next set's count at 0 ([reset]) only while the count is still the one
 * it logged ([isSameCount], its `repCountGuard`). If the tracker was reset while the write was out (the server's own
 * `set_logged` broadcast, which can come before the HTTP answer, or a step, exercise, lifter or workout change), the
 * count now is the next set's, and a late reset would wipe the reps the lifter has done in it.
 * Returns whether it reset.
 */
export function resetRepsIfSameSet(isSameCount: () => boolean, reset: () => void): boolean {
  if (!isSameCount()) return false;
  reset();
  return true;
}

/**
 * Whether a change of the shared session (a `session_state` broadcast) ends the current set: the
 * workout was completed (X → none) or replaced (X → Y), possibly by another client. A session
 * appearing (none → X) is how a Free Lift's first set gets its session, so it keeps the held count.
 */
export function isWorkoutEnded(
  previousSessionId: string | null | undefined,
  nextSessionId: string | null | undefined
): boolean {
  return Boolean(previousSessionId) && previousSessionId !== (nextSessionId ?? null);
}

export type RepsDecision =
  | { kind: 'log'; reps: number }
  | { kind: 'confirm'; suggestedReps: number };

/** Prefill for the confirm prompt: the step target, or 10 in Free Lift, kept within 1..500. */
export function suggestedReps(targetReps: number | null | undefined): number {
  const target = targetReps ?? FREE_LIFT_DEFAULT_REPS;
  if (!Number.isFinite(target) || target < 1) return FREE_LIFT_DEFAULT_REPS;
  return Math.min(Math.round(target), MAX_LOGGED_REPS);
}

/**
 * @param repsOverride an explicit count from the caller (auto-log, the confirm prompt); always used as-is.
 * @param countedReps the live rep counter.
 * @param targetReps the routine step's target, or undefined in Free Lift.
 */
export function decideRepsToLog(
  repsOverride: number | null | undefined,
  countedReps: number,
  targetReps: number | null | undefined,
  timedOnly = false
): RepsDecision {
  if (repsOverride != null) return { kind: 'log', reps: repsOverride };
  if (countedReps > 0) return { kind: 'log', reps: countedReps };
  if (timedOnly) return { kind: 'log', reps: 0 };
  return { kind: 'confirm', suggestedReps: suggestedReps(targetReps) };
}

/** Parses what the user entered; null (don't log) for blank, 0, decimals, non-numbers or more than 500. */
export function parseEnteredReps(text: string): number | null {
  const trimmed = text.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const n = Number(trimmed);
  return n >= 1 && n <= MAX_LOGGED_REPS ? n : null;
}

/** The load a frame reports, as far as a paused set must keep it to go on (`SetRepTracker`). */
export interface SetLoad {
  target_weight_lb?: number;
  profile_mode?: string;
  modifier_pct?: number;
}

const NO_LOAD: SetLoad = {};

/** Reps of a set done at one weight. */
export interface WeightPart {
  weightLb: number;
  reps: number;
}

/** As the kiosk's SetTiming.MAX_PARTS. */
const MAX_WEIGHT_PARTS = 50;

/** [parts] summing to [reps]: a correction made by hand is taken from, or added to, the end. Same as the kiosk's. */
export function fitWeightParts(parts: readonly WeightPart[], reps: number): WeightPart[] {
  const out = parts.map((p) => ({ ...p }));
  let over = out.reduce((n, p) => n + p.reps, 0) - reps;
  while (over > 0 && out.length > 0) {
    const last = out[out.length - 1];
    const taken = Math.min(over, last.reps);
    last.reps -= taken;
    over -= taken;
    if (last.reps === 0) out.pop();
  }
  if (over < 0 && out.length > 0) out[out.length - 1].reps -= over;
  return out;
}

function sameLoad(a: SetLoad, b: SetLoad, anyWeight: boolean): boolean {
  return (
    (anyWeight || a.target_weight_lb === b.target_weight_lb) &&
    a.profile_mode === b.profile_mode &&
    a.modifier_pct === b.modifier_pct
  );
}

/**
 * Below how many held reps a set paused by turning the weight off goes on at the next engagement
 * ({@link SetRepTracker.onFrame}'s `continueBelow`); null = the next engagement replaces it. A routine step: its
 * target ([stepTarget], null once logged). Free Lift: until it is logged, but not on a one-side move, where the next
 * engagement may be the other side: 10 + 10 is not a set of 20. Off the Tonal: never. Same rule as the kiosk.
 */
export function continueBelowOf(
  exercise: Pick<Exercise, 'place' | 'sides' | 'unilateral'> | null | undefined,
  inRoutine: boolean,
  stepTarget: number | null
): number | null {
  if (isOffTonal(exercise)) return null;
  if (inRoutine) return stepTarget;
  return sidesOf(exercise) === 'one-side' ? null : Infinity;
}

/**
 * Holds the current set's rep count across the motor board's own counter resets.
 * Mirrors the kiosk's `SetRepTracker.kt`.
 *
 * The Tonal V1 motor board zeroes its rep counter in the same telemetry frame that reports the
 * weight turning off (recorded on a real V1: 0 on → 2 on → 3 on → 4 on → 0 off), so the raw
 * `rep_count` already reads 0 when the user taps "Complete & Log Set" or the disengage auto-log runs.
 *
 * - The set count follows the board while it is above zero and is kept after weight off, until
 *   the set is logged or a new set starts.
 * - A later engagement that counts reps replaces it (latest engagement wins): no adding up across
 *   a re-grip, no keeping the highest.
 * - Except a paused set: in Free Lift until it is logged, on a routine step while the held count is
 *   below the step's target (`continueBelow`), an engagement at the load the set was released at
 *   (weight, mode, modifier) goes on counting from the held count. At another weight only on a routine
 *   step (`anyWeight`; `weightParts` says which reps were done at which), never in another mode, and not
 *   when the board restarted without the weight going off.
 * - `reset()` (set logged, reps reset, workout started or ended) and a change of `setKey` (user,
 *   routine step or exercise, see `setKeyOf`) start a new set at 0. What the board still shows at that moment belongs to the
 *   previous set and is subtracted until the board count drops again, so it is never counted twice.
 */
export class SetRepTracker {
  private held = 0;
  /** The held reps from before the weight was last turned back on, when the set counts on from them. */
  private carried = 0;
  /** The held reps by the weight they were counted at, in order. */
  private parts: WeightPart[] = [];
  /** What this engagement counted on the previous frame: 0 between engagements. */
  private lastCounted = 0;
  private lastWeightOn = false;
  /** The load the held count was released at; null while nothing held has been released. */
  private released: SetLoad | null = null;
  private baseline = 0;
  private lastBoardReps = 0;
  private key: string | null = null;
  private gen = 0;

  /** Reps of the current set: what COMPLETED REPS shows and what a log without an explicit count stores. */
  get setReps(): number {
    return this.held;
  }

  /**
   * Changes whenever the current set ends (`reset()`, or a `setKey` change). A prompt opened for a
   * set carries it, and is not logged once it no longer matches. Mirrors the kiosk's tracker.
   */
  get generation(): number {
    return this.gen;
  }

  /** The reps of `setReps` from before a pause; 0 for a set counted in one go. */
  get pausedReps(): number {
    return this.carried;
  }

  /** Which weight the [reps] to log were done at, when it changed during the set (one, if the others were corrected away); else null. */
  weightParts(reps: number): WeightPart[] | null {
    if (this.parts.length < 2) return null;
    const parts = fitWeightParts(this.parts, reps);
    return parts.length > 0 ? parts : null;
  }

  private notePart(weightLb: number | undefined): void {
    const noted = this.parts.reduce((n, p) => n + p.reps, 0);
    if (this.held < noted) this.parts = fitWeightParts(this.parts, this.held);
    if (this.held <= noted || weightLb === undefined) return;
    const last = this.parts[this.parts.length - 1];
    if (!last || (last.weightLb !== weightLb && this.parts.length < MAX_WEIGHT_PARTS)) {
      this.parts.push({ weightLb, reps: this.held - noted });
    } else {
      last.weightLb = Math.min(last.weightLb, weightLb);
      last.reps += this.held - noted;
    }
  }

  /**
   * Feed one telemetry frame; returns the current set's reps after it. `continueBelow` is the routine
   * step's target, Infinity in Free Lift, null off the Tonal or once the step's set is logged. `anyWeight`: a
   * set also goes on when only the weight was changed.
   */
  onFrame(
    boardReps: number,
    setKey: string,
    weightOn = true,
    continueBelow: number | null = null,
    load: SetLoad = NO_LOAD,
    anyWeight = false
  ): number {
    const reps = Number.isFinite(boardReps) ? Math.max(0, Math.trunc(boardReps)) : 0;
    const previousKey = this.key;
    this.key = setKey;
    if (previousKey !== null && previousKey !== setKey) this.reset();
    if (reps < this.baseline) this.baseline = 0; // the board restarted its count
    this.lastBoardReps = reps;
    // Off on the frame before too, with a released count held: a late frame's reps are no new engagement's.
    const late = !weightOn && !this.lastWeightOn && this.released !== null && this.lastCounted <= 0;
    this.lastWeightOn = weightOn;
    const counted = late ? 0 : reps - this.baseline;
    if (counted > 0) {
      // A board that keeps its count at weight off may start the next one without a 0 between them.
      if (this.lastCounted <= 0 || (this.released !== null && weightOn && counted < this.lastCounted)) {
        // This engagement's first counted rep: it goes on from a paused set, else replaces it.
        const continues =
          this.released !== null &&
          continueBelow !== null &&
          this.held < continueBelow &&
          sameLoad(this.released, load, anyWeight);
        this.carried = continues ? this.held : 0;
        if (!continues) this.parts = [];
        this.released = null;
      }
      this.held = this.carried + counted;
      this.notePart(load.target_weight_lb);
    }
    this.lastCounted = Math.max(counted, 0);
    if (!weightOn && this.held > 0 && this.released === null) {
      this.released = {
        target_weight_lb: load.target_weight_lb,
        profile_mode: load.profile_mode,
        modifier_pct: load.modifier_pct,
      };
    }
    return this.held;
  }

  /** Start a new set at 0 (set logged, reps reset, workout ended). */
  reset(): void {
    this.baseline = this.lastBoardReps;
    this.held = 0;
    this.carried = 0;
    this.parts = [];
    this.lastCounted = 0;
    this.released = null;
    this.gen += 1;
  }
}

/**
 * Feed one telemetry frame to [tracker], unless the server replayed it from its cache (`snapshot`,
 * sent on connect or while the daemon is away): a replay can be the startup default or out of date,
 * so it never counts reps for the current set. Returns the current set's reps.
 */
export function trackSetReps(
  tracker: SetRepTracker,
  frame: { rep_count: number; snapshot?: boolean; weight_enabled?: boolean } & SetLoad,
  setKey: string,
  continueBelow: number | null = null,
  anyWeight = false
): number {
  return frame.snapshot
    ? tracker.setReps
    : tracker.onFrame(frame.rep_count, setKey, frame.weight_enabled ?? true, continueBelow, frame, anyWeight);
}

/**
 * Whether a `set_logged` broadcast (a set logged by any client) used up the held count of the
 * current set: same exercise, and the same session unless this client has none yet. Without this a
 * second client keeps showing the same reps after weight off and could log them again. An
 * unrelated set (another exercise or session) leaves the count alone.
 */
export function isLoggedForCurrentSet(
  setLog: { sessionId?: string | null; exerciseId?: string | null } | null | undefined,
  activeSessionId: string | null | undefined,
  activeExerciseId: string | null | undefined
): boolean {
  if (!setLog?.exerciseId || setLog.exerciseId !== activeExerciseId) return false;
  return !activeSessionId || !setLog.sessionId || setLog.sessionId === activeSessionId;
}

/**
 * The reps [logs] add to a rep total: full-weight reps plus the reps Spotter or Burnout lightened (null on a set
 * that didn't measure them), only as many as the 500-rep cap leaves after the full reps (the server's
 * clampAssistedReps). Records and the rep goal read full-weight reps only.
 */
export function totalRepsOf(logs: ReadonlyArray<{ repsCompleted: number; assistedReps?: number | null }>): number {
  return logs.reduce((sum, s) => {
    const reps = s.repsCompleted ?? 0;
    const lighter = Number.isFinite(s.assistedReps) ? Math.max(Math.trunc(s.assistedReps as number), 0) : 0;
    return sum + reps + Math.min(lighter, Math.max(MAX_LOGGED_REPS - reps, 0));
  }, 0);
}

/**
 * Reps to auto-log when the weight turns off during a routine step, or null to not auto-log.
 * Uses the held set count, not the disengage frame's raw count (0 on a V1).
 */
export function autoLogReps(setReps: number, targetReps: number): number | null {
  return setReps > 0 && setReps >= targetReps ? setReps : null;
}

/**
 * Identifies the set the count belongs to; a change starts a new set in `SetRepTracker`. A change of
 * user, routine step or exercise is a new set, so one lifter's reps are never logged for another.
 * The workout session is not part of it: Free Lift creates its session while logging the first set,
 * which must not drop the count being logged (starting or finishing a workout resets explicitly).
 * Mirrors the kiosk's `SetRepTracker.setKeyOf`.
 */
export function setKeyOf(set: {
  userId: string | null | undefined;
  stepIdx: number;
  exerciseId: string | null | undefined;
}): string {
  return `${set.userId ?? 'none'}:${set.stepIdx}:${set.exerciseId ?? 'none'}`;
}

/** A PR hit with the session it was logged into, so one workout's PRs never show in another's summary. */
export interface SessionPrEntry {
  sessionId: string;
  hit: SessionPrHit;
}

/**
 * Records [hit] for [sessionId]: it replaces that session's earlier PR on the same exercise (in place, keeping the
 * order), and another session's PR on that exercise stays.
 */
export function recordSessionPr(list: SessionPrEntry[], sessionId: string, hit: SessionPrHit): SessionPrEntry[] {
  const idx = list.findIndex((e) => e.sessionId === sessionId && e.hit.exerciseId === hit.exerciseId);
  if (idx < 0) return [...list, { sessionId, hit }];
  return list.map((e, i) => (i === idx ? { sessionId, hit } : e));
}

/**
 * The PRs of [sessionId] (for its summary), and what stays: every other session's, so a workout whose finish
 * failed, or one left unfinished, keeps its own PRs out of the next workout's summary.
 */
export function takeSessionPrs(
  list: SessionPrEntry[],
  sessionId: string | null,
): { prs: SessionPrHit[]; rest: SessionPrEntry[] } {
  if (!sessionId) return { prs: [], rest: list };
  return {
    prs: list.filter((e) => e.sessionId === sessionId).map((e) => e.hit),
    rest: list.filter((e) => e.sessionId !== sessionId),
  };
}
