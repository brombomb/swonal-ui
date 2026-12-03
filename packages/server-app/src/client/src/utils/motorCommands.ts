import type { AccessoryType, DynamicMode, TelemetryFrame } from '../types';

export const MIN_WEIGHT_LB = 5;
export const MAX_WEIGHT_LB = 200;

/**
 * The modifier a mode actually uses, as the kiosk computes it (Units.effectiveModifierPct): eccentric and
 * Smart Flex add up to 60 %, chains up to 100 %, every other mode none.
 */
export function effectiveModifierPct(mode: string, modifierPct: number): number {
  const pct = Number.isFinite(modifierPct) ? modifierPct : 0;
  switch (mode.toLowerCase()) {
    case 'eccentric':
    case 'smart_flex':
      return Math.min(60, Math.max(0, pct));
    case 'chains':
      return Math.min(100, Math.max(0, pct));
    default:
      return 0;
  }
}

/**
 * The set_weight for [weightLb] in [profile]: within 5-200 lb, and lowered so the base plus the mode's added
 * weight never goes past 200 lb (as the kiosk's Units.clampWeightForDynamicMode). [requireDisengaged] for a load
 * this client makes by itself (a step, an exercise or workout change, a suggested weight): the daemon refuses it
 * while the weight is engaged instead of changing the weight mid-lift. Not for the lifter's own +/-, mode or
 * keypad: those adjust the lift in hand.
 */
export function setWeightMessage(
  weightLb: number,
  profile: DynamicMode,
  modifierPct: number,
  requireDisengaged = false
): Record<string, unknown> {
  const clamped = Math.min(MAX_WEIGHT_LB, Math.max(MIN_WEIGHT_LB, Math.round(weightLb * 2) / 2));
  const effMod = effectiveModifierPct(profile, modifierPct);
  const multiplier = 1 + effMod / 100;
  const safeTarget =
    clamped * multiplier > MAX_WEIGHT_LB
      ? Math.max(Math.floor((MAX_WEIGHT_LB / multiplier) * 2) / 2, MIN_WEIGHT_LB)
      : clamped;
  return {
    type: 'set_weight',
    weight_lb: safeTarget,
    profile,
    modifier_pct: effMod,
    ...(requireDisengaged ? { require_disengaged: true } : {}),
  };
}

/** The set_accessory for [accessory]; [requireDisengaged] as for [setWeightMessage]. */
export function setAccessoryMessage(accessory: AccessoryType, requireDisengaged = false): Record<string, unknown> {
  return { type: 'set_accessory', accessory, ...(requireDisengaged ? { require_disengaged: true } : {}) };
}

/**
 * Whether the last frame says a step or exercise change must wait: the weight reads on, or the daemon's link to
 * the motor board is down (the weight state isn't live). This client never turns the weight off for a change.
 */
export function holdsStepChange(frame: Pick<TelemetryFrame, 'weight_enabled' | 'link_lost'> | null): boolean {
  return Boolean(frame && (frame.weight_enabled || frame.link_lost === true));
}

export const STEP_HELD_WEIGHT_ON = 'Weight is on. Turn it off, then change the step.';
export const STEP_HELD_LINK_LOST = 'The motor is reconnecting. Change the step once it is back.';
export const SET_LOGGED_STEP_HELD = 'Set logged. Turn the weight off, then tap Next.';
export const SET_LOGGED_FINISH_HELD = 'Set logged. Turn the weight off, then tap Finish Workout.';

export const NO_REPS_WEIGHT_ON = 'No reps counted. Log the set once the weight is off.';

/**
 * How often an open "No reps counted" prompt re-checks whether the weight may be on: frames that stop come with no
 * event, so without a timer a stalled stream would leave the modal (and WEIGHT OFF behind it) up.
 */
export const REP_PROMPT_CHECK_MS = 250;

/** How long after this client asked for the weight on its request counts as still landing. */
export const ENGAGE_PENDING_MS = 750;

/**
 * How old this client's last live frame may be for its weight state to count: the kiosk's TELEMETRY_FRESH_MS
 * (1000 ms; the daemon streams at ~30 Hz, so that is many frames) plus 500 ms for the extra hops a web client's
 * frames take (daemon to server-app or the kiosk's embedded server, then Wi-Fi to the browser), so a jittery but
 * live link is not taken for a stalled one.
 */
export const LIVE_FRAME_FRESH_MS = 1500;

/** What this client knows of its telemetry stream, beyond the last frame itself. */
export interface FrameLiveness {
  /** Whether its socket to the server is open now. */
  socketOpen: boolean;
  /** When the last live (non-snapshot) frame came on the socket open now; null: none since it (re)opened. */
  lastLiveFrameAtMs: number | null;
}

/**
 * Whether the last frame's weight state counts as current: the socket is open and, while the server reports the
 * daemon connected ([daemonConnected]) or frames relayed from a paired kiosk's sync stream ([relayed]), or once a
 * live frame has come on the socket open now, a live frame came on it within [LIVE_FRAME_FRESH_MS]. With neither
 * reported and no live frame on this socket only the socket counts: nothing streams, so there is no motor state to
 * go stale (in server-app with no daemon the web's motor commands don't reach the motor at all). Frames that do come
 * with neither reported are relayed from a kiosk (the kiosk's embedded server) and can speak for a real motor, so
 * they must stay fresh as a daemon's do: a stalled stream there is not trusted. Fails closed: after a socket drop,
 * before the first live frame since a reconnect (while a daemon or relay is reported), when frames stop, or when the
 * clock steps back.
 */
export function frameIsLive(
  liveness: FrameLiveness,
  nowMs: number,
  daemonConnected: boolean,
  relayed = false
): boolean {
  if (!liveness.socketOpen) return false;
  const at = liveness.lastLiveFrameAtMs;
  if (!daemonConnected && !relayed && at === null) return true;
  return at !== null && nowMs - at >= 0 && nowMs - at <= LIVE_FRAME_FRESH_MS;
}

/**
 * Whether the weight may be on, for the "No reps counted" prompt (a modal that keeps WEIGHT OFF out of reach,
 * and this client never turns the weight off to open it): the last frame reads it on or the link lost
 * ([holdsStepChange]), it is a cached replay ([TelemetryFrame.snapshot]) rather than live, or this client asked
 * for the weight on within [ENGAGE_PENDING_MS] ([engageSentAtMs], null: never; a Smart Handle / Bar press relayed
 * as a `handle_event` while the weight read off counts as such a request too). No frame at all: no motor. A
 * cached replay counts only while the server reports the daemon connected ([daemonConnected]) or a paired kiosk's
 * relay ([relayed]): with neither reported it is all a client ever gets until frames relayed from a kiosk come (and
 * those must stay fresh; see [frameIsLive]). With [liveness], also while the last frame's weight state
 * isn't current ([frameIsLive]: the socket closed, no live frame since it reopened, or none lately), and, once
 * live frames come, from such an engage request until a live frame received after it. A step,
 * exercise or workout change waits on the same predicate, and an open prompt closes on it.
 */
export function weightMayBeOn(
  frame: Pick<TelemetryFrame, 'weight_enabled' | 'link_lost' | 'snapshot'> | null,
  engageSentAtMs: number | null,
  nowMs: number,
  daemonConnected = true,
  liveness?: FrameLiveness,
  relayed = false
): boolean {
  if (liveness && !frameIsLive(liveness, nowMs, daemonConnected, relayed)) return true;
  // Frames are coming (a live one is stamped): a Weight On (or relayed press) stays pending until a live frame
  // received after it says how it landed, not just for ENGAGE_PENDING_MS. A frame from before it can still be
  // fresh (LIVE_FRAME_FRESH_MS) once that window is over, and it can't speak for the engage. Bounded: with no
  // newer frame, frameIsLive fails LIVE_FRAME_FRESH_MS after the last one.
  if (
    liveness &&
    liveness.lastLiveFrameAtMs !== null &&
    engageSentAtMs !== null &&
    liveness.lastLiveFrameAtMs <= engageSentAtMs
  ) {
    return true;
  }
  if (holdsStepChange(frame) || ((daemonConnected || relayed) && frame?.snapshot === true)) return true;
  return engageSentAtMs !== null && nowMs - engageSentAtMs >= 0 && nowMs - engageSentAtMs < ENGAGE_PENDING_MS;
}

/**
 * What to tell the lifter when finishing the workout failed: the server's reason, else a generic one ([status] 0:
 * the request got no answer, as a network error's `Response.error()`).
 */
export function finishFailedNotice(status: number, body: unknown): string {
  const error = body && typeof body === 'object' ? (body as { error?: unknown }).error : undefined;
  if (typeof error === 'string' && error) return error;
  if (status === 0) return "The workout didn't finish. Try again.";
  return `The workout didn't finish (${status}). Try again.`;
}

/**
 * What to tell the lifter when starting a workout failed: the server's reason, else a generic one ([status] 0: the
 * request got no answer, as a network error's `Response.error()`).
 */
export function startFailedNotice(status: number, body: unknown): string {
  const error = body && typeof body === 'object' ? (body as { error?: unknown }).error : undefined;
  if (typeof error === 'string' && error) return error;
  if (status === 0) return "The workout didn't start. Try again.";
  return `The workout didn't start (${status}). Try again.`;
}

/**
 * A workout start or finish (a logged last set's included) whose request is out: one at a time, and while one is
 * out nothing else starts, finishes, moves the step, picks an exercise or logs the step shown.
 */
export type WorkoutTransition = 'start' | 'finish';

export const TRANSITION_PENDING_START = 'Wait for the workout to start.';
export const TRANSITION_PENDING_FINISH = 'Wait for the workout to finish.';

/** What to tell the lifter about a change refused while [transition] is out. */
export function transitionPendingNotice(transition: WorkoutTransition): string {
  return transition === 'start' ? TRANSITION_PENDING_START : TRANSITION_PENDING_FINISH;
}

export const SET_NOT_LOGGED_WORKOUT_CHANGED = "Set not logged: the workout changed before it could be saved.";

/**
 * A log of the step shown (a tap, or the release's auto-log) made while a workout start or finish was out waits for
 * it to settle, then: with the routine seq it was made at still current ([seqBefore] === [seqNow]: the start or
 * finish failed, the old step is still shown) it logs as usual; otherwise the workout changed, and the set isn't
 * logged against the new one (the lifter is told, [SET_NOT_LOGGED_WORKOUT_CHANGED]).
 */
export function logAfterTransition(seqBefore: number, seqNow: number): 'log' | 'workout_changed' {
  return seqBefore === seqNow ? 'log' : 'workout_changed';
}

/**
 * How long a workout start's or finish's request may take, its answer and body both, before it counts as a failed
 * one: while it is out the web client refuses logs, step moves, exercise picks and other starts and finishes, so a
 * request that hangs (a half-open socket after a Wi-Fi drop, a kiosk that sleeps mid-request, a stalled body) must
 * not hold them until the browser gives up.
 */
export const TRANSITION_REQUEST_TIMEOUT_MS = 15_000;

/**
 * A workout start's or finish's answer: [status] 0 and no [body] when it got none (the request failed, or
 * [TRANSITION_REQUEST_TIMEOUT_MS] passed first).
 */
export interface TransitionReply {
  ok: boolean;
  status: number;
  body: unknown;
}

const NO_TRANSITION_REPLY: TransitionReply = { ok: false, status: 0, body: null };

/**
 * Sends a workout start or finish and reads its JSON body within [timeoutMs]: past it the request is aborted and
 * counts as unanswered, even one whose headers said it went ahead. A failed request is unanswered too; a body that
 * isn't JSON is a null [TransitionReply.body]. An unanswered one isn't taken as failed before the server is asked
 * ([reconcileUnansweredTransition]).
 */
export async function requestTransition(
  url: string,
  init: RequestInit,
  timeoutMs: number = TRANSITION_REQUEST_TIMEOUT_MS,
  fetchImpl: typeof fetch = fetch
): Promise<TransitionReply> {
  const controller = new AbortController();
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timedOut = new Promise<null>((resolve) => {
    timer = setTimeout(() => {
      controller.abort();
      resolve(null);
    }, timeoutMs);
  });
  const exchange = (async (): Promise<TransitionReply | null> => {
    const resp = await fetchImpl(url, { ...init, signal: controller.signal });
    const body: unknown = await resp.json().catch(() => null);
    // The deadline cut its body off: no answer, however its headers read.
    if (controller.signal.aborted) return null;
    return { ok: resp.ok, status: resp.status, body };
  })().catch(() => null);
  try {
    // Raced as well, so a request that ignores the abort is bounded too.
    return (await Promise.race([exchange, timedOut])) ?? NO_TRANSITION_REPLY;
  } finally {
    clearTimeout(timer);
  }
}

/** The server's session state as `GET /api/state` reports it (its `sessionState`), as far as a reconcile reads it. */
export interface ServerSessionPointer {
  activeSessionId?: string | null;
  activeUserId?: string | null;
}

/**
 * Whether a workout start or finish whose request got no answer ([requestTransition]: no answer in time, or the
 * request failed) may have gone ahead on the server, read from the session state it reports now ([server]; null: it
 * couldn't be read, so not). A start may have if the active session is another one than [shownSessionId] (the one
 * active when it went out) and the lifter it started for ([startUserId]) is active; a finish may have if
 * [shownSessionId] is no longer the active session. Necessary, not enough: the active session also moves with no
 * finish (another client starts one, a server restart leaves none), so [reconcileUnansweredTransition] then checks
 * the session itself ([completedSessionOf], [sessionIsStartOf]).
 */
export function transitionAcceptedOnServer(
  transition: WorkoutTransition,
  shownSessionId: string | null,
  server: ServerSessionPointer | null,
  startUserId?: string | null
): boolean {
  if (!server) return false;
  const active = server.activeSessionId ?? null;
  if (transition === 'finish') return shownSessionId !== null && active !== shownSessionId;
  return active !== null && active !== shownSessionId && !!startUserId && server.activeUserId === startUserId;
}

/**
 * What a workout start that got no answer asked for: its lifter, the workout (template) it started, and the random
 * token its request carried ([newStartToken]), which the server keeps with the session that request made.
 */
export interface UnansweredStart {
  userId: string;
  templateId: string;
  startToken: string;
}

/**
 * A random token for one workout start (`POST /api/sessions` `startToken`): the server keeps it with the session
 * that start made and reports it (`GET /api/state` `activeStartToken`), so a start that got no answer adopts only
 * its own session, never one another client started for the same lifter and workout meanwhile. From
 * `crypto.getRandomValues`, which (unlike `randomUUID`) a page served over plain http on the LAN has too.
 */
export function newStartToken(cryptoImpl: Pick<Crypto, 'getRandomValues'> = globalThis.crypto): string {
  const bytes = cryptoImpl.getRandomValues(new Uint8Array(16));
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

/**
 * Whether the server's state (`GET /api/state` body, [stateBody]) allows the active session to be [startToken]'s
 * start: a server that keeps start tokens (it reports `activeStartToken`, `null` for a session made with none)
 * matches only that same token. A server with no such field (the kiosk's embedded server, an older `server-app`)
 * can't tell, so this passes and the lifter, workout and unfinished checks (`sessionIsStartOf`) decide, as they did
 * before tokens.
 */
export function startTokenMatches(stateBody: unknown, startToken: string | null | undefined): boolean {
  if (!stateBody || typeof stateBody !== 'object') return false;
  if (!('activeStartToken' in stateBody)) return true;
  if (!startToken) return false;
  return (stateBody as { activeStartToken?: unknown }).activeStartToken === startToken;
}

/**
 * Whether [sessionId], the session the server now reports active, is the one an unanswered start of [start] made,
 * read from the lifter's sessions (`GET /api/sessions?userId=`, [sessions]; null: they couldn't be read, so not): it
 * must be listed for that lifter, unfinished and of the workout the start asked for. Another session active for the
 * lifter (a Free Lift session the kiosk made for a first set, another routine started on the kiosk) is not this
 * start's, so the start counts as failed rather than showing a workout the server isn't running.
 */
export function sessionIsStartOf(
  sessions: unknown,
  sessionId: string | null | undefined,
  start: UnansweredStart
): boolean {
  if (!sessionId || !Array.isArray(sessions)) return false;
  const session = sessions.find((s) => (s as { id?: unknown } | null)?.id === sessionId) as
    | { userId?: unknown; templateId?: unknown; completedAt?: unknown }
    | undefined;
  if (!session) return false;
  return session.userId === start.userId && session.templateId === start.templateId && !session.completedAt;
}

/**
 * The session [sessionId] as the server lists it (`GET /api/sessions`, [sessions]; null: they couldn't be read), if
 * it was completed (a non-null `completedAt`), else null: an unanswered finish went ahead only if its own session
 * was completed, not just because another session became active or none is.
 */
export function completedSessionOf(sessions: unknown, sessionId: string | null | undefined): Record<string, unknown> | null {
  if (!sessionId || !Array.isArray(sessions)) return null;
  const session = sessions.find((s) => (s as { id?: unknown } | null)?.id === sessionId) as
    | Record<string, unknown>
    | undefined;
  if (!session || session.completedAt === null || session.completedAt === undefined || session.completedAt === '') {
    return null;
  }
  return session;
}

/**
 * For a start or finish [requestTransition] got no answer for: asks the server (`GET /api/state`, bounded by
 * [timeoutMs]) whether it may have gone ahead ([transitionAcceptedOnServer]), so one the server accepted after all is
 * applied rather than counted as failed. A start ([start]: its lifter, workout and token) went ahead only if the
 * session now active is the one its own request made: the server reports its token as the active session's
 * ([startTokenMatches]; a server that reports none adopts nothing), and the lifter's sessions list it unfinished and
 * of that workout (`GET /api/sessions?userId=`, also bounded by [timeoutMs]; [sessionIsStartOf]). A finish went ahead only if [shownSessionId] itself is now completed: the latest
 * sessions are read (`GET /api/sessions`, bounded by [timeoutMs]; [completedSessionOf]). Accepted: an ok reply (for a
 * start, its body names that session; for a finish, it is the completed session, as `/complete` answers); otherwise,
 * or with no answer here either, the unanswered reply as before.
 */
export async function reconcileUnansweredTransition(
  transition: WorkoutTransition,
  shownSessionId: string | null,
  start?: UnansweredStart | null,
  timeoutMs: number = TRANSITION_REQUEST_TIMEOUT_MS,
  fetchImpl: typeof fetch = fetch
): Promise<TransitionReply> {
  const reply = await requestTransition('/api/state', { method: 'GET' }, timeoutMs, fetchImpl);
  const state = reply.ok ? ((reply.body as { sessionState?: ServerSessionPointer } | null)?.sessionState ?? null) : null;
  if (!transitionAcceptedOnServer(transition, shownSessionId, state, start?.userId)) return NO_TRANSITION_REPLY;
  if (transition === 'finish') {
    // Not the session's owner: in a Work-In the active lifter may not be the one who started it.
    const latest = await requestTransition('/api/sessions', { method: 'GET' }, timeoutMs, fetchImpl);
    const completed = latest.ok ? completedSessionOf(latest.body, shownSessionId) : null;
    return completed ? { ok: true, status: 200, body: completed } : NO_TRANSITION_REPLY;
  }
  if (!start || !startTokenMatches(reply.body, start.startToken)) return NO_TRANSITION_REPLY;
  const activeSessionId = state?.activeSessionId ?? null;
  const sessions = await requestTransition(
    `/api/sessions?userId=${encodeURIComponent(start.userId)}`,
    { method: 'GET' },
    timeoutMs,
    fetchImpl
  );
  if (!sessions.ok || !sessionIsStartOf(sessions.body, activeSessionId, start)) return NO_TRANSITION_REPLY;
  return { ok: true, status: 200, body: { id: activeSessionId } };
}

export const STEP_HELD_NOT_LIVE = "Waiting for the motor's state. Change the step in a moment.";

/**
 * Why a step change waits (see [weightMayBeOn]): the weight on (or just asked for), the link lost, or no live frame
 * yet ([notLive]: the last frame isn't current, see [frameIsLive]).
 */
export function stepHeldNotice(
  frame: Pick<TelemetryFrame, 'weight_enabled' | 'link_lost' | 'snapshot'> | null,
  notLive = false
): string {
  if (notLive) return STEP_HELD_NOT_LIVE;
  if (frame?.weight_enabled) return STEP_HELD_WEIGHT_ON;
  if (frame?.link_lost === true) return STEP_HELD_LINK_LOST;
  if (frame?.snapshot === true) return STEP_HELD_NOT_LIVE;
  return STEP_HELD_WEIGHT_ON;
}

/**
 * Whether an error frame is a daemon refusal server-app took as another sender's and relayed marked so: its own
 * command's (its Work-In rotation weight, `origin: 'server'`) or another client's set_weight
 * (`origin: 'other-client'`). Never a refusal of this client's.
 */
export function isOthersRefusal(msg: { origin?: unknown }): boolean {
  return msg.origin === 'server' || msg.origin === 'other-client';
}

/** How long after this client sent a command an error naming it counts as the answer to it. */
export const REFUSAL_MATCH_MS = 5000;

export const LOAD_REFUSED_WEIGHT_ON = "The weight was on, so that change didn't load. Turn the weight off and try again.";
export const LOAD_REFUSED_LINK_LOST = "The motor is reconnecting, so that change didn't load. Try again once it is back.";

/**
 * What to tell the lifter about an error frame, or null. Only an error naming a command (set_weight,
 * set_accessory) this client sent within [REFUSAL_MATCH_MS] counts: the server relays the daemon's errors to
 * every client, so another client's refused load is not this one's to report, nor one the server marks as
 * another sender's ([isOthersRefusal]). [lastSentAtMs]: when this client last sent each command.
 */
export function refusalNotice(
  msg: { type?: unknown; command?: unknown; code?: unknown; message?: unknown; origin?: unknown },
  lastSentAtMs: Record<string, number>,
  nowMs: number
): string | null {
  if (msg.type !== 'error' || typeof msg.command !== 'string' || isOthersRefusal(msg)) return null;
  const sentAt = lastSentAtMs[msg.command];
  if (sentAt === undefined || nowMs - sentAt < 0 || nowMs - sentAt > REFUSAL_MATCH_MS) return null;
  if (msg.code === 'ENGAGED') return LOAD_REFUSED_WEIGHT_ON;
  if (msg.code === 'LINK_LOST') return LOAD_REFUSED_LINK_LOST;
  return typeof msg.message === 'string' && msg.message ? msg.message : null;
}

export type LoadCommand = 'set_weight' | 'set_accessory';

/**
 * A flagged load (set_accessory, set_weight) this client made for a step, exercise or workout change: [seq] is
 * the change it belongs to (workoutStartSeq), [sentAtMs] when it went out (or was owed).
 */
export interface StepLoad {
  seq: number;
  sentAtMs: number;
  msg: Record<string, unknown>;
  /**
   * The lifter the load is for, for one made for a lifter (a lifter switch's suggested weight): it goes out only
   * while that lifter is the active one ([stepLoadIsForLifter]). Unset for a change's own loads.
   */
  userId?: string;
}

export type StepLoads = Partial<Record<LoadCommand, StepLoad>>;

/** Whether [load] may go out while [activeUserId] is the active lifter: one made for a lifter only for that lifter. */
export function stepLoadIsForLifter(load: StepLoad, activeUserId: string | null | undefined): boolean {
  return load.userId === undefined || load.userId === activeUserId;
}

/**
 * [loads] without those made for a lifter other than [activeUserId]: when the active lifter moves on (this
 * client's switch, or the kiosk, a Companion or a Work-In rotation moving it), the old lifter's suggested weight
 * would otherwise go out as the new lifter's load.
 */
export function withoutOtherLiftersLoads(loads: StepLoads, activeUserId: string | null | undefined): StepLoads {
  const out: StepLoads = {};
  for (const cmd of ['set_accessory', 'set_weight'] as const) {
    const load = loads[cmd];
    if (load && stepLoadIsForLifter(load, activeUserId)) out[cmd] = load;
  }
  return out;
}

export const STEP_LOAD_OWED_WEIGHT_ON = "The weight is on, so the new step's settings load once it is off.";
export const STEP_LOAD_OWED_LINK_LOST = "The motor is reconnecting, so the new step's settings load once it is back.";
export const STEP_LOAD_OWED_NOT_LIVE = "The new step's settings load once the motor's state is live.";

/**
 * The step load an error frame refuses, or null: a refusal coded ENGAGED or LINK_LOST naming a command whose last
 * send by this client ([lastSentAtMs]) was that step load ([lastStepLoads]), within [REFUSAL_MATCH_MS], and not one
 * the server marks as another sender's ([isOthersRefusal]). The screen
 * already shows the change (a change shows its step, then sends its load), so the refused load is owed, not
 * dropped: the motor would otherwise keep the old attachment and weight under the new step.
 */
export function refusedStepLoad(
  msg: { type?: unknown; command?: unknown; code?: unknown; origin?: unknown },
  lastStepLoads: StepLoads,
  lastSentAtMs: Record<string, number>,
  nowMs: number
): StepLoad | null {
  if (msg.type !== 'error' || (msg.code !== 'ENGAGED' && msg.code !== 'LINK_LOST')) return null;
  if (isOthersRefusal(msg)) return null;
  if (msg.command !== 'set_weight' && msg.command !== 'set_accessory') return null;
  const load = lastStepLoads[msg.command];
  const sentAt = lastSentAtMs[msg.command];
  if (!load || sentAt === undefined || load.sentAtMs !== sentAt) return null;
  if (nowMs - sentAt < 0 || nowMs - sentAt > REFUSAL_MATCH_MS) return null;
  return load;
}

/**
 * An owed step load a manual send of its kind (the lifter's own +/-, mode or keypad weight) superseded (every send
 * drops the owed load of its kind): [load] as it was owed, [sentAtMs] when that manual send went out.
 */
export interface SupersededStepLoad {
  load: StepLoad;
  sentAtMs: number;
  /**
   * The loads (weight, mode and modifier) of the manual sends over [load] no live frame has shown yet, and that the
   * last frame did not already show when they went out ([withManualWeightSent]): a frame showing one is that send
   * accepted, so [load] was overridden for good ([supersededAfterFrame]).
   */
  unshownLoads?: ManualWeightLoad[];
}

/** A manual set_weight's whole load, as a frame shows it: weight, mode and modifier. */
export interface ManualWeightLoad {
  weight_lb: number;
  profile: string;
  modifier_pct: number;
}

type FrameLoad = Pick<TelemetryFrame, 'target_weight_lb' | 'profile_mode' | 'modifier_pct'>;

/** Whether [frame] shows [load]: its weight, mode and modifier all. */
function frameShowsManualLoad(frame: FrameLoad, load: ManualWeightLoad): boolean {
  return (
    frame.target_weight_lb === load.weight_lb && frame.profile_mode === load.profile && frame.modifier_pct === load.modifier_pct
  );
}

/**
 * The owed step load to owe again when the daemon refuses the manual send that superseded it ([superseded], see
 * [SupersededStepLoad]), or null: a refusal matching that send as [refusedStepLoad] matches a step load's (this
 * client's last send of that command, within [REFUSAL_MATCH_MS]), while the change it belongs to is still shown
 * ([currentSeq]), nothing of its kind is owed since ([owed]: a newer load), and, for a load made for a lifter, that
 * lifter is still the active one ([activeUserId]). Without it the new step would run at the old weight.
 */
export function supersededLoadToRestore(
  msg: { type?: unknown; command?: unknown; code?: unknown; origin?: unknown },
  superseded: SupersededStepLoad | null,
  lastSentAtMs: Record<string, number>,
  nowMs: number,
  currentSeq: number,
  owed: StepLoads,
  activeUserId?: string | null
): StepLoad | null {
  if (!superseded) return null;
  const cmd = superseded.load.msg.type as LoadCommand;
  const sent: StepLoads = { [cmd]: { ...superseded.load, sentAtMs: superseded.sentAtMs } };
  if (!refusedStepLoad(msg, sent, lastSentAtMs, nowMs)) return null;
  if (superseded.load.seq !== currentSeq || owed[cmd] || !stepLoadIsForLifter(superseded.load, activeUserId)) return null;
  return superseded.load;
}

/**
 * What a manual weight send leaves superseded ([SupersededStepLoad]), sent at [sentAtMs]: the owed step weight it
 * dropped ([owed]), or, with none owed (an earlier manual send dropped it, its refusal not in yet), the one an
 * earlier send superseded ([prev]), carried forward to this send: only this client's last send's refusal is matched,
 * so if both are refused the step weight is still owed again. [prev] is carried only while the earlier send's answer
 * may still be out (sent within [REFUSAL_MATCH_MS]; a live frame showing its whole load, weight, mode and modifier,
 * clears it, [supersededAfterFrame]):
 * once that send was accepted, the lifter's weight overrode the step weight, and a later refused send must not put
 * the old one back. It is still restored only for its own change and lifter ([supersededLoadToRestore]).
 */
export function supersededAfterManualSend(
  owed: StepLoad | undefined,
  prev: SupersededStepLoad | null,
  sentAtMs: number
): SupersededStepLoad | null {
  if (owed) return { load: owed, sentAtMs };
  if (!prev || sentAtMs - prev.sentAtMs < 0 || sentAtMs - prev.sentAtMs > REFUSAL_MATCH_MS) return null;
  return { ...prev, sentAtMs };
}

/**
 * [superseded] with the manual set_weight [msg] just sent over it noted as not shown yet ([unshownLoads]: its weight,
 * mode and modifier), unless [lastFrame] already shows that whole load: a frame showing it then would not tell an
 * accepted send from a refused one. A mode-only or modifier-only change at the same weight is noted too.
 */
export function withManualWeightSent(
  superseded: SupersededStepLoad | null,
  msg: Record<string, unknown>,
  lastFrame: FrameLoad | null
): SupersededStepLoad | null {
  if (!superseded) return superseded;
  const { weight_lb, profile, modifier_pct } = msg;
  if (typeof weight_lb !== 'number' || typeof profile !== 'string' || typeof modifier_pct !== 'number') return superseded;
  const load: ManualWeightLoad = { weight_lb, profile, modifier_pct };
  if (lastFrame && frameShowsManualLoad(lastFrame, load)) return superseded;
  return { ...superseded, unshownLoads: [...(superseded.unshownLoads ?? []), load] };
}

/**
 * [superseded] after [frame]: null once a live frame (not a cached snapshot, link up) shows the whole load (weight,
 * mode and modifier) of a manual send over it not shown before ([SupersededStepLoad.unshownLoads]): that send was
 * accepted, so the step weight it dropped stays dropped, even if a later manual send is refused.
 */
export function supersededAfterFrame(
  superseded: SupersededStepLoad | null,
  frame: FrameLoad & Pick<TelemetryFrame, 'snapshot' | 'link_lost'>
): SupersededStepLoad | null {
  if (!superseded || frame.snapshot === true || frame.link_lost === true) return superseded;
  return superseded.unshownLoads?.some((load) => frameShowsManualLoad(frame, load)) ? null : superseded;
}

/**
 * Whether [frame], a live one (not a cached snapshot, board link up), shows [load] already applied: a set_weight's
 * weight, mode and modifier all as the frame reads them (the daemon stores them as sent), a set_accessory's
 * attachment as the frame's.
 */
export function stepLoadShownApplied(
  load: StepLoad,
  frame: Pick<TelemetryFrame, 'target_weight_lb' | 'profile_mode' | 'modifier_pct' | 'accessory' | 'snapshot' | 'link_lost'>
): boolean {
  if (frame.snapshot === true || frame.link_lost === true) return false;
  const msg = load.msg;
  if (msg.type === 'set_weight') {
    return (
      frame.target_weight_lb === msg.weight_lb && frame.profile_mode === msg.profile && frame.modifier_pct === msg.modifier_pct
    );
  }
  if (msg.type === 'set_accessory') return frame.accessory === msg.accessory;
  return false;
}

/**
 * [owed] without the loads a live [frame] shows already applied ([stepLoadShownApplied]); [owed] itself when none
 * is. A refusal names no request, so it is matched to this client's last send of its command by timing alone
 * ([refusedStepLoad], [supersededLoadToRestore]): with two sends of one command in flight, the first one's refusal
 * can be taken as the step load's, which the motor then accepted. Dropped once a frame shows it, such a load is
 * never resent later over a weight or attachment the lifter has set since.
 */
export function withoutAppliedStepLoads(
  owed: StepLoads,
  frame: Pick<TelemetryFrame, 'target_weight_lb' | 'profile_mode' | 'modifier_pct' | 'accessory' | 'snapshot' | 'link_lost'>
): StepLoads {
  let out: StepLoads | null = null;
  for (const cmd of ['set_accessory', 'set_weight'] as const) {
    const load = owed[cmd];
    if (load && stepLoadShownApplied(load, frame)) {
      out ??= { ...owed };
      delete out[cmd];
    }
  }
  return out ?? owed;
}

/** What to tell the lifter when a step load is owed: by the refusal's code, else by the last frame ([notLive]: see [stepHeldNotice]). */
export function stepLoadOwedNotice(
  code: unknown,
  frame: Pick<TelemetryFrame, 'weight_enabled' | 'link_lost' | 'snapshot'> | null,
  notLive = false
): string {
  if (code === 'LINK_LOST') return STEP_LOAD_OWED_LINK_LOST;
  if (code === undefined && notLive) return STEP_LOAD_OWED_NOT_LIVE;
  if (code === undefined && frame && !frame.weight_enabled) {
    if (frame.link_lost === true) return STEP_LOAD_OWED_LINK_LOST;
    if (frame.snapshot === true) return STEP_LOAD_OWED_NOT_LIVE;
  }
  return STEP_LOAD_OWED_WEIGHT_ON;
}

/** How long after a refused step load its resend waits first, as the kiosk's LOAD_REFUSAL_BACKOFF_MS. */
export const STEP_LOAD_RESEND_BACKOFF_MS = 1000;
/** The longest a resend waits after refusals that keep coming, as the kiosk's LOAD_REFUSAL_BACKOFF_MAX_MS. */
export const STEP_LOAD_RESEND_BACKOFF_MAX_MS = 30_000;

/** When an owed step load may go out again: [streak] refusals in a row, the next try not before [retryAtMs]. */
export interface ResendBackoff {
  streak: number;
  retryAtMs: number;
}

export const NO_RESEND_BACKOFF: ResendBackoff = { streak: 0, retryAtMs: 0 };

/**
 * The backoff after a step load of the change shown was refused: [STEP_LOAD_RESEND_BACKOFF_MS] first, doubling with
 * each refusal in a row up to [STEP_LOAD_RESEND_BACKOFF_MAX_MS]. A refusal can come at once, on the very frame that
 * resent the load (the kiosk's embedded server refuses a flagged load on the spot during its own refusal backoff),
 * so without one the load would go out, and be refused, on every live weight-off frame.
 */
export function backoffAfterRefusal(backoff: ResendBackoff, nowMs: number): ResendBackoff {
  const streak = backoff.streak + 1;
  const delay = Math.min(STEP_LOAD_RESEND_BACKOFF_MAX_MS, STEP_LOAD_RESEND_BACKOFF_MS * 2 ** Math.min(streak - 1, 5));
  return { streak, retryAtMs: nowMs + delay };
}

/** Whether [backoff] lets an owed step load go out now; a clock that stepped back by more than the most it waits does. */
export function resendBackoffPassed(backoff: ResendBackoff, nowMs: number): boolean {
  return nowMs >= backoff.retryAtMs || backoff.retryAtMs - nowMs > STEP_LOAD_RESEND_BACKOFF_MAX_MS;
}

/**
 * Whether to tell the lifter [notice] about a step load owed for the change [seq]: once per change and notice,
 * not on every refusal of its resends. [lastShown]: the last one shown, or null.
 */
export function owedNoticeIsNew(lastShown: { seq: number; notice: string } | null, seq: number, notice: string): boolean {
  return !lastShown || lastShown.seq !== seq || lastShown.notice !== notice;
}

/**
 * The owed step loads to send on [frame], in the order a change sends them (attachment, then weight), or none:
 * only on a live frame (not a cached replay) that reads the weight off with the board link up and no engage of
 * this client's own pending ([weightMayBeOn]), only those of the change still shown ([currentSeq]): a newer
 * change sends its own, only once [backoff] has passed since a refusal ([resendBackoffPassed]), and one made for a
 * lifter only while that lifter is the active one ([activeUserId], see [stepLoadIsForLifter]).
 */
export function stepLoadsToResend(
  owed: StepLoads,
  currentSeq: number,
  frame: Pick<TelemetryFrame, 'weight_enabled' | 'link_lost' | 'snapshot'> | null,
  engageSentAtMs: number | null,
  nowMs: number,
  backoff: ResendBackoff = NO_RESEND_BACKOFF,
  activeUserId?: string | null
): StepLoad[] {
  if (!frame || frame.snapshot === true || weightMayBeOn(frame, engageSentAtMs, nowMs)) return [];
  if (!resendBackoffPassed(backoff, nowMs)) return [];
  return (['set_accessory', 'set_weight'] as const)
    .map((cmd) => owed[cmd])
    .filter(
      (load): load is StepLoad =>
        load !== undefined && load.seq === currentSeq && stepLoadIsForLifter(load, activeUserId)
    );
}

/**
 * A routine step logged while its advance is held (the weight may be on): [seq] is the change it was logged at
 * (workoutStartSeq), [userIds] every lifter who logged their set on it. Each of them is refused a second log there
 * until the routine moves on (which bumps the seq); any other lifter on it (a Work-In partner rotated to, or a
 * lifter switched to) logs their own set, as on the kiosk.
 */
export interface HeldLoggedStep {
  seq: number;
  userIds: string[];
}

/** Whether [userId] already logged the held step [seq] ([held]): a second log there is refused. */
export function loggedOnHeldStep(held: HeldLoggedStep | null, seq: number, userId: string): boolean {
  return held !== null && held.seq === seq && held.userIds.includes(userId);
}

/** [held] with [userId] logged on the step [seq]: added to the lifters who logged it, or a new step's first. */
export function withLoggedOnHeldStep(held: HeldLoggedStep | null, seq: number, userId: string): HeldLoggedStep {
  if (!held || held.seq !== seq) return { seq, userIds: [userId] };
  return held.userIds.includes(userId) ? held : { seq, userIds: [...held.userIds, userId] };
}

