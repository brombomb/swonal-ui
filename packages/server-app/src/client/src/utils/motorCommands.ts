import type { AccessoryType, DynamicMode, Exercise, RoutineStep, StepLoadStatus } from '../types';
import { effectiveModifierPct, setWeightCommand } from './units';
import { MOTOR_SLEEPING, MOTOR_SLEEPING_NOTICE, MOTOR_WAKING_NOTICE } from './accessoryDeclaration';

// The motor messages this client sends and what it tells the lifter about the answers. The client only asks: a
// kiosk owes a step's load until the weight is off, server-app refuses one while the weight is on (the client then
// owes it itself, OwedStepLoad), and nothing here turns the weight off to make a change.

/** A weight with its mode and modifier, as a routine step or a suggestion gives it. */
export interface WeightLoad {
  weightLb: number;
  mode: DynamicMode;
  modifierPct: number;
  /**
   * An AUTO routine step's exercise and rep goal: a kiosk loads the lifter's own AUTO weight for them (Auto-Adjust),
   * and [weightLb], the step's own weight, only where it has none to give (Auto-Adjust off, or a kiosk too old to
   * know AUTO step loads). While it can't tell the lifter's AUTO weight yet it refuses the load (AUTO_UNKNOWN) rather
   * than load [weightLb]. server-app has no Auto-Adjust, so its flagged set_weight carries the step's own weight.
   * `oneStepRoutine` (this client's own, not sent): the step is its routine's only one, so that refusal can't be
   * answered by going to the step again ([AUTO_UNKNOWN_ONE_STEP]).
   */
  auto?: { exerciseId: string; targetReps: number; programLoadPct?: number; oneStepRoutine?: true };
  /**
   * What this weight is for, as server-app commits it: the lifter, and the workout (null: none, Free Lift). server-app
   * refuses it on receipt (NOT_CURRENT) if either isn't the current one there; one it already forwarded isn't undone.
   */
  forUserId?: string;
  forSessionId?: string | null;
}

/** The motor's lowest weight (the daemon's default minimum), the only load a move done off the Tonal ever asks for. */
export const OFF_TONAL_WEIGHT_LB = 5;

/** Whether [exercise] is done off the Tonal (place `off-tonal`: dumbbells, bodyweight). Unknown counts as on it. */
export function isOffTonal(exercise: Pick<Exercise, 'place'> | null | undefined): boolean {
  return exercise?.place === 'off-tonal';
}

/**
 * The load to ask for on [exercise]: [load] as given, but on a move done off the Tonal always the motor's lowest weight
 * in standard at 0% (never the step's own weight, which is the dumbbell's, nor an AUTO weight), also where [load] is
 * null, so the weight on the dial before it never stays on.
 */
export function loadForExercise(
  exercise: Pick<Exercise, 'place'> | null | undefined,
  load: WeightLoad | null
): WeightLoad | null {
  if (!isOffTonal(exercise)) return load;
  return { weightLb: OFF_TONAL_WEIGHT_LB, mode: 'standard', modifierPct: 0 };
}

/** Weight On on a move done off the Tonal: refused, nothing sent (WEIGHT OFF is never refused). */
export const OFF_TONAL_WEIGHT_ON_REFUSED =
  'This move is done off the Tonal, so Weight On is off. Log your reps and the weight you used.';

/** The lifter's own weight, mode or coach load on a move done off the Tonal: the motor gets its lowest weight only. */
export const OFF_TONAL_MOTOR_LOWEST = 'This move is done off the Tonal, so the motor stays at its lowest weight.';

/**
 * The weight a set of [exercise] is logged at from this client: on a move done off the Tonal the step's own weight (the
 * one to pick up; the motor only ever had its lowest), else [motorTargetLb] as before. Off the Tonal with no step weight
 * (a Free Lift, or a step with none) it is the lowest weight, [OFF_TONAL_WEIGHT_LB], never the motor's target: right after
 * an off-Tonal move is picked while another load is on, the lowest weight is still owed and the target can read that load.
 */
export function loggedWeightLb(
  exercise: Pick<Exercise, 'place'> | null | undefined,
  step: Pick<RoutineStep, 'targetWeightLb'> | null | undefined,
  motorTargetLb: number
): number {
  if (!isOffTonal(exercise)) return motorTargetLb;
  if (step && step.targetWeightLb >= OFF_TONAL_WEIGHT_LB) return step.targetWeightLb;
  return OFF_TONAL_WEIGHT_LB;
}

/** The load a routine [step] asks for: its weight, mode and modifier, and for an AUTO step what picks the lifter's. */
export function routineStepLoad(
  step: Pick<RoutineStep, 'targetWeightLb' | 'mode' | 'modifierPct' | 'autoWeight' | 'programLoadPct' | 'exerciseId' | 'targetReps'>,
  routineStepCount?: number
): WeightLoad {
  const oneStep = routineStepCount === 1 ? { oneStepRoutine: true as const } : {};
  return {
    weightLb: step.targetWeightLb,
    mode: step.mode,
    modifierPct: step.modifierPct,
    ...(step.autoWeight === true
      ? { auto: { exerciseId: step.exerciseId, targetReps: step.targetReps, ...(step.programLoadPct != null ? { programLoadPct: step.programLoadPct } : {}), ...oneStep } }
      : {}),
  };
}

/** The weight fields for [load], sized as the kiosk sizes them ([setWeightCommand]). */
function weightFields(load: WeightLoad): { weight_lb: number; profile: DynamicMode; modifier_pct: number } {
  return { profile: load.mode, ...setWeightCommand(load.weightLb, load.mode, load.modifierPct) };
}

/**
 * The weight fields of a step_load for [load]: as [weightFields], except an AUTO step's. Its weight_lb is only a
 * placeholder (the kiosk loads the lifter's own AUTO weight), so its % goes untrimmed (the mode's effective %): the
 * kiosk trims it at the base it actually loads (Units.capModifierPct), and the daemon refuses anything over the top.
 * Trimmed here against the placeholder, a 100 lb step at Eccentric 60% on a 100 lb machine would load the lifter's
 * 60 lb AUTO weight at 0% instead of 60%.
 */
function stepLoadWeightFields(load: WeightLoad): { weight_lb: number; profile: DynamicMode; modifier_pct: number } {
  const fields = weightFields(load);
  return load.auto ? { ...fields, modifier_pct: effectiveModifierPct(load.mode, load.modifierPct) } : fields;
}

/**
 * The set_weight for [weightLb] in [profile] (see [weightFields]). [requireDisengaged] for a load the app makes
 * by itself, sent this way only to a server without step_load: refused under load instead of changing the
 * weight mid-lift.
 */
export function setWeightMessage(
  weightLb: number,
  profile: DynamicMode,
  modifierPct: number,
  requireDisengaged = false
): Record<string, unknown> {
  return {
    type: 'set_weight',
    ...weightFields({ weightLb, mode: profile, modifierPct }),
    ...(requireDisengaged ? { require_disengaged: true } : {}),
  };
}

/** The set_accessory for [accessory]; [requireDisengaged] as for [setWeightMessage]. */
export function setAccessoryMessage(accessory: AccessoryType, requireDisengaged = false): Record<string, unknown> {
  return { type: 'set_accessory', accessory, ...(requireDisengaged ? { require_disengaged: true } : {}) };
}

/**
 * The step_load asking a kiosk for a step's attachment and weight. The kiosk sends it while the weight is
 * off and owes it while the weight is on, answering with step_load_status for [id]. [userId]: drop it if the
 * active lifter is no longer this one by the time it arrives. An AUTO step's load ([WeightLoad.auto]) adds
 * `auto: true` with the step's exerciseId and targetReps; weight_lb stays the step's own weight, and its % isn't
 * trimmed against it ([stepLoadWeightFields]).
 */
export function stepLoadMessage(
  id: string,
  userId: string | null | undefined,
  accessory: AccessoryType | null | undefined,
  load: WeightLoad | null | undefined,
  sessionId?: string | null
): Record<string, unknown> {
  return {
    type: 'step_load',
    // Explicit null restores Free Lift only if no replacement session has started.
    ...(sessionId === null ? { requireNoSession: true } : sessionId ? { sessionId } : {}),
    id,
    ...(userId ? { userId } : {}),
    ...(accessory ? { accessory } : {}),
    ...(load ? stepLoadWeightFields(load) : {}),
    ...(load?.auto ? { auto: true, exerciseId: load.auto.exerciseId, targetReps: load.auto.targetReps, ...(load.auto.programLoadPct != null ? { programLoadPct: load.auto.programLoadPct } : {}) } : {}),
  };
}

/**
 * What to tell the lifter about the server's answer to this client's step_load, or null when there is nothing
 * to say (it went out). Owed, superseded, dropped and refused each carry the server's own wording.
 */
export function stepLoadStatusNotice(status: Pick<StepLoadStatus, 'state' | 'message'>): string | null {
  if (status.state === 'sent') return null;
  return typeof status.message === 'string' && status.message ? status.message : null;
}

/** A step_load this client sent for the step shown: its id, and how many app loads it had sent then (appLoadSeqRef). */
export interface SentStepLoad {
  id: string;
  seq: number;
  /** An AUTO step that is its routine's only one, as it was sent ([WeightLoad.auto]). */
  oneStepRoutine?: true;
}

/**
 * The step loads sent for the step shown once a lifter switch's own ([switchLoads], the list its step load started)
 * joins the ones sent for that step before it ([sameStepLoads]). The switch's load is for the step shown, so it is
 * counted as that step's loads are: at [seqAtStepChange], the count the step was handled at, not its own. An
 * AUTO_UNKNOWN refusal of it then clears with the next step change (stepChangeClearsStepLoadRefusal), and a step change
 * that sends no load (a partner rotation's) drops it with the rest.
 */
export function stepLoadsWithSwitchLoad(
  switchLoads: readonly SentStepLoad[],
  sameStepLoads: readonly SentStepLoad[],
  seqAtStepChange: number
): SentStepLoad[] {
  return [...switchLoads.map((load) => ({ ...load, seq: seqAtStepChange })), ...sameStepLoads];
}

/**
 * The active lifter the server last reported (a `session_state` or `/api/state`), as it reported it: an id no lifter
 * this client knows yet stays that id, not the lifter shown in its place. With how many changes of it this client
 * has seen (it only grows).
 */
export interface ActiveLifterReport {
  userId: string | null;
  changes: number;
}

/** [prev] after the server reports [userId] active: the same report if that lifter was already reported, else a change. */
export function nextActiveLifterReport(prev: ActiveLifterReport, userId: string | null | undefined): ActiveLifterReport {
  const reported = userId ?? null;
  return reported === prev.userId ? prev : { userId: reported, changes: prev.changes + 1 };
}

/**
 * Whether a lifter switch's weight for [userId] is still theirs to send, from the active lifter the server reported
 * when the switch was sent ([atSwitch]) and has reported since ([now]). Yes while nothing changed since (the switch
 * not reported yet, or its lifter already active), or the one change since is to the lifter picked (the switch's
 * own). No once any other change was reported: another lifter, also one this client doesn't know yet, one changed
 * back to the lifter before, or the lifter picked again after another (B, C, then B): another client picked since,
 * and that pick owns the weight. On server-app the weight is a `set_weight` with no lifter, so nothing else turns it
 * away (a kiosk's step load names the lifter, and the kiosk drops it for another).
 */
export function switchWeightStillDue(userId: string, atSwitch: ActiveLifterReport, now: ActiveLifterReport): boolean {
  if (now.changes === atSwitch.changes) return now.userId === atSwitch.userId;
  return now.changes === atSwitch.changes + 1 && now.userId === userId;
}

/**
 * What a step_load_status does to the notice shown: `{ show }` its message, `'clear'` a step load's notice that no
 * longer holds, or null. Only the answer to this client's newest step load ([newestId]) counts, except an
 * AUTO_UNKNOWN refusal (below). Once that one is sent, any step load's notice shown ([noticeStepLoadId] not null) is
 * cleared, an older one's too: an owed load it spoke of was replaced by the one that just went out. A notice about
 * something else (a refused manual load) stays.
 *
 * `untilStepChanges`: an AUTO step refused because the kiosk can't tell its weight yet (AUTO_UNKNOWN). Nothing was
 * loaded and nothing loads its AUTO weight later (a lifter switch can still load a weight, DECISIONS.md limit 6),
 * while the motor is ready to engage on the previous step's load, so the lifter
 * is told until the step changes, as for a refused step load on server-app (isStepLoadRefusal). A `'clear'` leaves
 * that kept notice: a newer load for the same step (a lifter switch's, a weight alone) doesn't load all the refused
 * one didn't.
 * For the same reason an AUTO_UNKNOWN refusal of an older load for the step shown ([stepLoads]: the step loads sent for
 * it) is shown too, even when that newer load was sent before the refusal came back; one for a step the lifter has
 * left is not, even the newest load when the step change that left it sent none. `sentAtSeq`: the refused load's
 * own [SentStepLoad.seq], so a newer load sent since doesn't keep the notice past the next step change
 * (stepChangeClearsStepLoadRefusal). A refused load sent for a routine's only step ([SentStepLoad.oneStepRoutine]):
 * the kiosk's "go to the step again" can't be done (Next and Prev don't move), so its notice is AUTO_UNKNOWN_ONE_STEP.
 */
export function stepLoadAnswerEffect(
  status: Pick<StepLoadStatus, 'id' | 'state' | 'message' | 'reason'>,
  newestId: string | null,
  noticeStepLoadId: string | null,
  stepLoads: readonly SentStepLoad[]
): { show: string; untilStepChanges?: true; sentAtSeq?: number } | 'clear' | null {
  if (status.id === null) return null;
  const notice = stepLoadStatusNotice(status);
  if (notice !== null && status.state === 'refused' && status.reason === 'AUTO_UNKNOWN') {
    // The newest load too, only while it is the step shown's: a step change that sends none leaves it newest.
    const sent = stepLoads.find((load) => load.id === status.id);
    if (!sent) return null;
    return { show: sent.oneStepRoutine ? AUTO_UNKNOWN_ONE_STEP : notice, untilStepChanges: true, sentAtSeq: sent.seq };
  }
  if (status.id !== newestId) return null;
  if (notice) return { show: notice };
  return noticeStepLoadId !== null ? 'clear' : null;
}

/**
 * An AUTO_UNKNOWN refusal's notice in a one-step routine ([stepLoadAnswerEffect]): the kiosk's own message tells the
 * lifter to go to the step again, which a routine with no other step can't do.
 */
export const AUTO_UNKNOWN_ONE_STEP =
  "The kiosk was still loading this lifter's AUTO weight, so this step's attachment and weight were not loaded. Set them yourself before lifting.";
export const ACCESSORY_REFUSED_WEIGHT_ON = 'Turn the weight off first to change the attachment.';
export const WEIGHT_REFUSED_WEIGHT_ON = 'Turn the weight off first to change the weight.';
export const LOAD_REFUSED_LINK_LOST = "The motor is reconnecting, so that change didn't load. Try again once it is back.";
/**
 * An app-made load (a step's attachment or weight) refused because the weight is on that is not owed (OwedStepLoad
 * dropped it, or it couldn't be owed): it was not loaded, and nothing loads it later or offers to ask again, so the
 * lifter sets them. The attachment and weight go out as two commands,
 * each checked on its own, so the other one may have loaded: the notice doesn't say neither did. Shown until the
 * step changes.
 */
export const STEP_LOAD_REFUSED_WEIGHT_ON =
  "The weight was on, so this step's attachment, weight or both were not loaded. Turn the weight off and set them yourself before lifting.";
/**
 * An app-made load refused because the weight is on, now owed on server-app (see OwedStepLoad): it goes out once
 * live frames have read the weight off for a moment. Shown until it goes out, the lifter sets it, the step changes,
 * or it is dropped (then STEP_LOAD_REFUSED_WEIGHT_ON, or STEP_LOAD_REFUSED_LINK_LOST after a link loss, takes its
 * place).
 */
export const STEP_LOAD_OWED_WEIGHT_ON =
  "The weight is on, so this step's attachment, weight or both load once you turn the weight off.";
/**
 * An owed load's delivery (see OwedStepLoad) that the motor didn't take for another reason than the weight being on:
 * an error naming no command (a weight outside the daemon's bounds, or one server-app can't read), or another code
 * than ENGAGED or LINK_LOST. It isn't sent again, so the lifter sets it. Shown until the step changes.
 */
export const STEP_LOAD_NOT_LOADED =
  "The motor didn't take this step's attachment, weight or both. Set them yourself before lifting.";
/**
 * An owed load's delivery (see OwedStepLoad) that only a frame showed on the motor, from a daemon that doesn't answer
 * a load once its write returned (no `load_acks`): its frames show a weight's target while the write is still in
 * flight, and the write can still fail, so whether it loaded isn't known. Kept until the lifter dismisses it or a
 * later delivery is confirmed (a daemon that answers loads), the step change included.
 */
export const STEP_LOAD_UNCONFIRMED =
  "Couldn't confirm the load was applied (motor software too old to confirm). Check the weight before lifting.";
/**
 * As STEP_LOAD_UNCONFIRMED: the motor refused this client's load (a step load, from any daemon, or its delivery, from
 * a daemon that answers loads) under load, and only a frame shows its value on the motor (someone else's, perhaps a
 * write still in flight, which can fail, or one the motor already held), so it isn't known to be on the motor. Kept
 * and cleared the same way.
 */
export const STEP_LOAD_UNCONFIRMED_REFUSED =
  "Couldn't confirm the load was applied (the motor refused it while the weight was on, though the same value shows). Check the weight before lifting.";
/** Whether [notice] says an owed load's delivery couldn't be confirmed (kept until dismissed or a confirmed one). */
export function isUnconfirmedLoadNotice(notice: string | null): boolean {
  return notice === STEP_LOAD_UNCONFIRMED || notice === STEP_LOAD_UNCONFIRMED_REFUSED;
}
/** As STEP_LOAD_REFUSED_WEIGHT_ON, for an app-made load refused because the motor was reconnecting. */
export const STEP_LOAD_REFUSED_LINK_LOST =
  "The motor was reconnecting, so this step's attachment, weight or both were not loaded. Once it is back, with the weight off, set them yourself before lifting.";
/**
 * Whether a step change clears a step-load refusal's notice kept until the step changes. [noticeLoadSeq]: how many
 * app loads this client had sent when the notice came; [loadSeqAtLastStepChange]: how many it had sent when the step
 * change before this one was handled. A refusal of the loads this step change sent can come back before the change
 * is handled (it renders after an await), so a notice about loads sent since the step change before it stays.
 */
export function stepChangeClearsStepLoadRefusal(noticeLoadSeq: number, loadSeqAtLastStepChange: number): boolean {
  return noticeLoadSeq <= loadSeqAtLastStepChange;
}

/**
 * Whether [notice] says a step's load was refused: nothing loads it later, or (owed) it loads once the weight is
 * off, so it stays until the step changes (or the owed load goes out).
 */
export function isStepLoadRefusal(notice: string): boolean {
  return (
    notice === STEP_LOAD_REFUSED_WEIGHT_ON ||
    notice === STEP_LOAD_REFUSED_LINK_LOST ||
    notice === STEP_LOAD_OWED_WEIGHT_ON ||
    notice === STEP_LOAD_NOT_LOADED ||
    notice === STEP_LOAD_REFUSED_NOT_CURRENT
  );
}
export const LOAD_REFUSED_LOCKED = "The kiosk is locked, so that change didn't load.";
/** server-app refused a step's weight meant for a lifter or workout that is no longer the current one (NOT_CURRENT). */
export const STEP_LOAD_REFUSED_NOT_CURRENT =
  "Another lifter or workout was picked before this step's weight reached the motor, so it was not loaded. Set the weight for what is on screen now.";

/**
 * Whether this client's last set_weight and last set_accessory were each app-made (a step's), kept apart so a
 * refusal is matched to the last load of its own command: the lifter's own tap of one kind, sent while the
 * refusal of a step's load is still coming back, doesn't turn that refusal into a passing notice.
 */
export interface LastLoadWasApp {
  set_weight: boolean;
  set_accessory: boolean;
}

/**
 * What to tell the lifter about an error frame refusing one of this client's loads, or null. The server marks a
 * refusal that answers someone else's command (its own rotation load, another client's load) with an `origin`, so
 * only an unmarked one is reported. [appLoad]: the last load this client sent was an app-made one (a step's), so a
 * weight-on or link-lost refusal says the step's load was not loaded; per command ([LastLoadWasApp]), the last load
 * of the refused command's kind. An unmarked set_weight refusal with no code (from the kiosk/server) or an unmarked
 * command-less daemon error with no code (e.g., an older daemon refusing a combined or disabled mode) shows its
 * message as a passing notice. [askedForWeightOn]: this client has just sent a Weight On. The server relays the refusal of
 * one to every client as it came, so only the one that asked says anything.
 */
export function refusalNotice(
  msg: { type?: unknown; command?: unknown; code?: unknown; origin?: unknown; message?: unknown },
  lastLoadWasApp: boolean | LastLoadWasApp = false,
  askedForWeightOn = false
): string | null {
  if (msg.type !== 'error' || msg.origin !== undefined) return null;
  if (msg.command === undefined && msg.code === undefined) {
    return typeof msg.message === 'string' && msg.message ? msg.message : null;
  }
  // Weight On refused in deep sleep: say so, or the tap does nothing and the lifter can't tell why.
  if (msg.code === MOTOR_SLEEPING && (msg.command === 'enable_weight' || msg.command === 'toggle_weight')) {
    if (!askedForWeightOn) return null;
    return typeof msg.message === 'string' && /waking/i.test(msg.message) ? MOTOR_WAKING_NOTICE : MOTOR_SLEEPING_NOTICE;
  }
  if (msg.command !== 'set_weight' && msg.command !== 'set_accessory') return null;
  const appLoad = typeof lastLoadWasApp === 'boolean' ? lastLoadWasApp : lastLoadWasApp[msg.command];
  if (msg.code === 'ENGAGED') {
    if (appLoad) return STEP_LOAD_REFUSED_WEIGHT_ON;
    return msg.command === 'set_accessory' ? ACCESSORY_REFUSED_WEIGHT_ON : WEIGHT_REFUSED_WEIGHT_ON;
  }
  if (msg.code === 'LINK_LOST') return appLoad ? STEP_LOAD_REFUSED_LINK_LOST : LOAD_REFUSED_LINK_LOST;
  if (msg.code === 'LOCKED') return LOAD_REFUSED_LOCKED;
  if (msg.code === 'NOT_CURRENT') return STEP_LOAD_REFUSED_NOT_CURRENT;
  if (msg.code === undefined && msg.command === 'set_weight' && typeof msg.message === 'string' && msg.message) {
    return msg.message;
  }
  return null;
}

/** The server's reason from a failed request's body, if it gave one. */
function bodyError(body: unknown): string | null {
  const error = body && typeof body === 'object' ? (body as { error?: unknown }).error : undefined;
  return typeof error === 'string' && error ? error : null;
}

/** What to tell the lifter when the server answered a workout start with an error: its reason, else a generic one. */
export function startFailedNotice(status: number, body: unknown): string {
  return bodyError(body) ?? `The workout didn't start (${status}). Try again.`;
}

/** What to tell the lifter when finishing the workout failed: the server's reason, else a generic one. */
export function finishFailedNotice(status: number, body: unknown): string {
  return bodyError(body) ?? `The workout didn't finish (${status}). Try again.`;
}

/** A start that got no answer: the server may still have started it (its session_state then shows the workout). */
export const START_UNREACHABLE = "Couldn't reach the server; check the workout before trying again.";
/**
 * A finish that got no answer: the workout is kept here, but the server may still have finished it (its
 * session_state then ends the session and the Finish button goes; finishing it again is a no-op there).
 */
export const FINISH_UNREACHABLE = "Couldn't reach the server; the workout may have finished. Check before trying again.";
/** A step or exercise change with the socket closed: nothing could be sent, so nothing changes. */
export const NOT_CONNECTED = 'Not connected: nothing changed.';
/** A logged set's next step with the socket closed: the screen moves on, but its load could not be asked for. */
export const NEXT_LOAD_NOT_SENT = "Not connected: the next step's weight wasn't sent.";
/**
 * A start, finish or lifter switch the server took while the socket closed: its attachment and weight could not be
 * asked for (nothing resends them), so the lifter checks them before lifting.
 */
export const LOAD_NOT_SENT = "Not connected: the attachment and weight weren't sent. Check them before lifting.";
