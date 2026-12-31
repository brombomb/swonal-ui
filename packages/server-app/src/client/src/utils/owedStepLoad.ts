import type { AccessoryType } from '../types';
import { setAccessoryMessage, setWeightMessage, type WeightLoad } from './motorCommands';

// On server-app (the home-server setup) a step's attachment and weight go out as a flagged set_accessory and
// set_weight, which are refused while the weight is on. A part refused that way is owed here and sent again, once,
// when live telemetry received after the refusal has read the weight off, with the motor link up, for
// [OWED_LOAD_SETTLE_MS] (AGENTS.md section 2.2: never on a frame replayed from the server's cache, one sent while the
// board link is down, or one read before a link drop). It goes out flagged again, so the daemon still refuses it if
// the weight came on meanwhile. Unlike the kiosk, a set with reps counted holds nothing: the lifter moved the step on
// themselves. A kiosk that serves the page owes its step loads itself (step_load), so this is used only where step
// loads go out flagged.

/** The motor command a refusal answers: the step's attachment or its weight. */
export type OwedPart = 'set_accessory' | 'set_weight';

/** What a step load (or a delivery of an owed one) sent: either may be null. */
export interface StepLoadParts {
  accessory: AccessoryType | null;
  load: WeightLoad | null;
}

/** The fields of a telemetry frame this reads. Anything missing or of the wrong type counts as unknown. */
export interface OwedLoadFrame {
  snapshot?: unknown;
  link_lost?: unknown;
  weight_enabled?: unknown;
  mode?: unknown;
  accessory?: unknown;
  target_weight_lb?: unknown;
  profile_mode?: unknown;
  modifier_pct?: unknown;
  /** True when the daemon answers a flagged load with `load_applied` once its write returned. */
  load_acks?: unknown;
}

/** A socket message that may be a live reading of the command daemon ([isCommandDaemonReading]). */
export interface DaemonReadingMessage {
  type?: unknown;
  source?: unknown;
  daemonLinkId?: unknown;
}

/**
 * Whether [message] is a live reading of the daemon this client's commands go to, on the link this client last
 * heard is up ([daemonLinkId], from `daemon_status`): a telemetry frame `server-app` relayed from it
 * (`source: 'daemon'`), or the `daemon_decision` it sends in their place while a paired kiosk's frames are shown.
 * Only such a reading counts for the owed step load ([OwedStepLoad.frame]): a kiosk's frame, an untagged one or one
 * from an earlier link counts for nothing (it neither sends, settles, finds it set nor drops it), as its attachment
 * and weight needn't be that daemon's.
 */
export function isCommandDaemonReading(message: DaemonReadingMessage, daemonLinkId: string | null): boolean {
  if (daemonLinkId === null || message.daemonLinkId !== daemonLinkId) return false;
  return message.type === 'daemon_decision' || (message.type === 'telemetry' && message.source === 'daemon');
}

/**
 * The shared session the owed step load was last checked against. The hook tells it every session id it learns, from
 * a session_state or a bootstrap reply, in whichever order they come: a change is checked once, when the first of
 * them brings it ([sessionChangeDropsOwedLoad]), and the other then finds nothing changed.
 */
export class OwedLoadSession {
  private last: string | null = null;

  /** The shared session is [next]: whether that drops the owed load ([own]: this client's own session changes). */
  seen(next: string | null, own: OwnSessionChanges): boolean {
    const previous = this.last;
    this.last = next;
    return sessionChangeDropsOwedLoad(previous, next, own);
  }
}

/**
 * What a frame (or a load_applied, or a refusal: [takeRefusalEnd]) did to the owed load: sent it ([partial]: a part
 * of it was dropped since it was owed, by a lifter change or a change someone else made, so not all of it loads),
 * dropped it (and why), its load_applied answered all of a sent delivery ([delivered]: it loaded, with nothing owed),
 * a frame showed all that was owed set by someone else and that is known to be on the motor ([satisfied]: only an
 * attachment, [shownIsSet]: nothing left to send, and nothing wrong), or nothing. [unconfirmed]: nothing is left to
 * send, but a weight of it only a frame showed on the motor (from a daemon that doesn't answer loads, or a value
 * someone else set after this client's was refused: either may be a write still in flight, which can fail), so
 * whether it is on the motor isn't known.
 */
export type OwedFrameResult =
  | { deliver: StepLoadParts; partial: boolean; requests: StepLoadRequests }
  | { dropped: 'link' | 'changed' | 'step' }
  | { satisfied: true }
  | { delivered: true }
  | { unconfirmed: true }
  | null;

/**
 * What a refusal of this client's step load meant ([OwedStepLoad.refused]): the part is owed; nothing is owed, as a
 * live frame shows its weight on the motor, but only that frame does ('unconfirmed': this client's write never ran, so
 * the value is what the motor held, or someone else's write, perhaps still in flight, and nothing tells which: the
 * lifter is told to check the weight); nothing more to tell now ('applied': an attachment a fresh frame shows, which
 * is set ([shownIsSet]), a part its own load_applied answered, one the motor shows another value for since it landed,
 * a delivery's part still awaiting its load_applied
 * ([OwedStepLoad.takeRefusalEnd] says how that wait ended), or an unconfirmed one while the rest of the step's load is
 * still owed or awaited, whose end then says it); or it is nothing of this client's step load to owe.
 */
export type OwedRefusal = 'owed' | 'applied' | 'unconfirmed' | false;

/**
 * The wait before an owed load whose delivery was refused goes out again: 1 s, doubling per refused delivery in a
 * row, up to 30 s. The first delivery waits for nothing. A daemon that refuses every flagged load while its frames
 * read the weight off (a disengage it hasn't confirmed) would otherwise get it on every frame, 30 times a second.
 */
export function owedLoadBackoffMs(refusedDeliveries: number): number {
  return refusedDeliveries <= 0 ? 0 : Math.min(1000 * 2 ** (refusedDeliveries - 1), 30_000);
}

/**
 * How many deliveries of an owed load may be refused in a row before it is given up (the lifter is then told to set
 * it by hand). With [owedLoadBackoffMs] between them that is about half a minute: a daemon that keeps refusing while
 * its frames read the weight off isn't retried for as long as that lasts.
 */
export const OWED_LOAD_MAX_REFUSED_DELIVERIES = 6;

/**
 * How long live frames must keep reading the weight off, with the link up, before an owed load goes out. A change
 * someone makes as the weight comes off (the kiosk's own attachment pick under load: the daemon turns the weight off
 * and then switches it; the kiosk's own owed load, sent at its first weight-off frame) shows in the frames meanwhile
 * and cancels that part, instead of this one landing after it and replacing it.
 */
export const OWED_LOAD_SETTLE_MS = 500;

/**
 * The longest gap between two weight-off frames that still counts as one settle time ([OWED_LOAD_SETTLE_MS]): the
 * time between them is only known to be weight-off if frames kept coming. The daemon's frames come at about 30 Hz
 * and a paired kiosk's at 2 Hz (every 500 ms), so a longer gap is a stall, and the settle time starts again with the
 * frame that ends it.
 */
export const OWED_LOAD_MAX_FRAME_GAP_MS = 1000;

/**
 * How long after a step load was sent a refusal can still be its answer. `server-app` relays a refusal it can't
 * attribute, unmarked, to every client whose load it forwarded in the last 10 s (`CLIENT_REFUSAL_MATCH_MS`), so one
 * coming later answers someone else's.
 */
export const OWED_LOAD_REFUSAL_MATCH_MS = 10_000;

/**
 * How recent the last live reading must be for a refusal to find a part already on the motor ([OwedStepLoad.refused]:
 * 'applied'). `server-app` refuses a load `ENGAGED` also when the daemon's state is unknown or over 1 s old
 * (`DAEMON_STATE_FRESH_MS`); an older reading here may no longer show what the motor holds, so the part is owed
 * instead, and a new reading that shows it settles it ([OwedStepLoad.frame]). Half that, as this client gets each
 * reading a little after the server does: the daemon's frames come about 30 times a second, and a `daemon_decision`
 * at least every 0.25 s.
 */
export const OWED_LOAD_FRESH_MS = 500;

/**
 * The weight a step load sends on server-app: [load], unless the caller took a count of lifter changes before it
 * awaited something ([takenSeq]: a set log before it was posted, -1 when another lifter than the set's was chosen
 * already; a workout start before its request; a lifter switch after choosing the lifter, before loading their
 * records), the count has moved since ([nowSeq]), and the lifter chosen now ([chosenNow]) isn't the one the weight is
 * for ([forLifter]). Sent now (or owed until the weight is off) it would be for one who never chose it: left out, as a
 * kiosk drops a step load for a lifter no longer active (server-app refuses one naming a lifter it no longer has active,
 * but one this client has chosen already may not be the server's yet). The lifter it
 * is for chosen again (a workout start's own switch to its lifter, a switch confirmed after a stale report) keeps it.
 * A send that takes no count (a step change) keeps its weight.
 */
export function weightForChosenLifter(
  load: WeightLoad | null,
  forLifter: string | undefined,
  takenSeq: number | undefined,
  nowSeq: number,
  chosenNow: string | null
): WeightLoad | null {
  if (takenSeq === undefined || takenSeq === nowSeq) return load;
  return forLifter !== undefined && forLifter !== '' && forLifter === chosenNow ? load : null;
}

/**
 * The motor messages for [parts], as a step load or an owed load's delivery sends them on server-app: the attachment,
 * then the weight, each flagged require_disengaged, so the daemon refuses them while the weight is on. Nothing else:
 * never an enable, toggle or disable.
 */
export function flaggedStepLoadMessages(
  { accessory, load }: StepLoadParts,
  requests: StepLoadRequests = NO_REQUESTS
): Record<string, unknown>[] {
  const messages: Record<string, unknown>[] = [];
  if (accessory) messages.push(withRequest(setAccessoryMessage(accessory, true), requests.accessory));
  if (load) {
    const weight = setWeightMessage(load.weightLb, load.mode, load.modifierPct, true);
    // What it is for (lifter, workout): server-app refuses it on receipt if either isn't the current one there.
    if (load.forUserId) weight.forUserId = load.forUserId;
    if (load.forSessionId !== undefined) weight.forSessionId = load.forSessionId;
    messages.push(withRequest(weight, requests.load));
  }
  return messages;
}

/**
 * The request id each part of a delivery names (null: none), which the daemon's `load_applied` for that part echoes
 * ([OwedStepLoad.applied]).
 */
export interface StepLoadRequests {
  accessory: string | null;
  load: string | null;
}

const NO_REQUESTS: StepLoadRequests = { accessory: null, load: null };

/** [message] naming [request], when there is one. */
function withRequest(message: Record<string, unknown>, request: string | null): Record<string, unknown> {
  return request === null ? message : { ...message, request };
}

/** The session changes this client made itself ([sessionChangeDropsOwedLoad]). */
export interface OwnSessionChanges {
  /** The sessions this client started (its Start's reply said so), newest last. */
  started: readonly string[];
  /** The sessions this client finished (its Finish's reply said so), newest last. */
  finished: readonly string[];
}

/** How many sessions each list of [OwnSessionChanges] keeps: enough for any session_state still coming. */
const OWN_SESSIONS_KEPT = 16;

/** Notes [id] as a session this client itself [how] (started or finished). */
export function noteOwnSession(own: OwnSessionChanges, how: 'started' | 'finished', id: string): void {
  own[how] = [...own[how].filter((kept) => kept !== id), id].slice(-OWN_SESSIONS_KEPT);
}

/**
 * Whether the shared session going from [previous] to [next] drops the owed step load: when another client ended
 * the workout shown (finished it, or started another in its place), the load this client owes is for a workout
 * that is no longer the one on the motor. Not when this client did it itself ([own]: it finished [previous], or
 * started [next], as its own request's reply said): the load it sends for its new step stays owed even when that
 * session_state comes after the refusal. One that comes before the reply is taken as another client's, which drops
 * only what was owed for the step before (its Start or Finish moved the step on before its request went out, and
 * sends its new load after the reply). Nor when a session appears where none was (a Free Lift set's, the same
 * workout going on: isWorkoutEnded); a workout started then loads its own step, which a frame shows as a change
 * ([OwedStepLoad.frame]).
 */
export function sessionChangeDropsOwedLoad(
  previous: string | null,
  next: string | null,
  own: OwnSessionChanges
): boolean {
  if (previous === null || previous === next) return false;
  return next === null ? !own.finished.includes(previous) : !own.started.includes(next);
}

interface SentLoad extends StepLoadParts {
  /** The step it was sent for (the hook's workoutStartSeqRef). */
  stepSeq: number;
  /** When each part was sent (the client's clock): see [OWED_LOAD_REFUSAL_MATCH_MS]. */
  atMs: Record<PartKey, number>;
  /** Whether it was a delivery of an owed load (its refusal then backs off). */
  delivery: boolean;
  /** A delivery's parts dropped before it went out: owed again, it is still only part of the step's load. */
  dropped: Record<PartKey, boolean>;
  /**
   * The parts a live frame has shown land on the motor since: shown after a fresh reading at the send, or a frame
   * since, showed the motor holding something else for that part. A refusal of one later isn't this load's. A
   * frame showing the part with no other value seen first proves nothing: it may be what the motor held before the
   * daemon took this send.
   */
  seen: Record<PartKey, boolean>;
  /** The parts a fresh reading at the send, or a frame since, showed the motor holding something else for. */
  differed: Record<PartKey, boolean>;
  /**
   * A delivery's parts that no live frame has shown on the motor yet and no reply has answered: the lifter's notice
   * stays until they show ([OwedFrameResult] delivered), and an error that isn't an `ENGAGED` refusal ends them as
   * not loaded ([OwedStepLoad.deliveryFailed]).
   */
  awaiting: Record<PartKey, boolean>;
  /** What the motor held for each part when a delivery went out (null: not known, or not a delivery). */
  prior: Record<PartKey, string | null>;
  /**
   * How a delivery's part ended without loading for sure, kept apart from [awaiting]: 'changed' when a frame showed
   * someone else's value land for it instead, 'failed' when an error answered it ([OwedStepLoad.deliveryFailed]),
   * 'unconfirmed' when only a frame showed a weight: from a daemon that doesn't answer loads (its frames show a
   * weight's target while the write is still in flight, and the write can still fail), or, from any daemon, a value
   * someone else set after this client's part was refused ([OwedStepLoad.refused], [OwedStepLoad.frame]). Never an
   * attachment a frame showed: that is set ([shownIsSet]). A part its load_applied answered, or that the lifter set
   * themselves, has none. What the end of the wait reports follows it
   * ([waitEnd]).
   */
  outcome: Record<PartKey, PartOutcome>;
  /**
   * The request id a delivery's part named, when the daemon answers a flagged load with `load_applied` once its
   * write returned (its frames said `load_acks`): that part then loads only on that answer ([OwedStepLoad.applied]),
   * never on a frame, as the daemon shows a weight's target while its write is still in flight and puts the previous
   * one back if the write fails. Null: a frame showing it on the motor ends the wait (an older daemon).
   */
  request: Record<PartKey, string | null>;
}

/** How a delivery's part ended without loading for sure ([SentLoad.outcome]); null when it loaded or is still awaited. */
type PartOutcome = 'changed' | 'failed' | 'unconfirmed' | null;

/**
 * How a delivery's wait that ended with nothing owed is told: not at all after a part an error answered (the lifter
 * was told it didn't load, and nothing says otherwise now), as not all loaded after a part someone else changed, else
 * loaded.
 */
function endOfWait(sent: SentLoad): OwedFrameResult {
  const end = waitEnd(sent);
  if (end === 'failed') return null;
  if (end === 'unconfirmed') return { unconfirmed: true };
  return end === 'changed' ? { dropped: 'changed' } : { delivered: true };
}

/**
 * What a delivery's wait ended in: 'failed' when an error answered a part (the lifter was told already, and nothing
 * may say it loaded), 'changed' when someone else's value landed for a part, or a part was dropped before it went out
 * ([SentLoad.dropped]: not all of it loaded, however the rest was answered), 'unconfirmed' when only a frame showed a
 * part, else 'loaded'.
 */
function waitEnd(sent: SentLoad): 'failed' | 'changed' | 'unconfirmed' | 'loaded' {
  const outcomes = [sent.outcome.accessory, sent.outcome.load];
  if (outcomes.includes('failed')) return 'failed';
  if (outcomes.includes('changed') || sent.dropped.accessory || sent.dropped.load) return 'changed';
  if (outcomes.includes('unconfirmed')) return 'unconfirmed';
  return 'loaded';
}

/** What a delivery's wait ending (a pick, a lifter change, a newer load) leaves nothing owed as ([OwedEmptied]). */
function emptiedByWaitEnd(sent: SentLoad): OwedEmptied {
  const end = waitEnd(sent);
  if (end === 'failed') return false;
  if (end === 'unconfirmed') return 'unconfirmed';
  return end === 'changed' ? 'partial' : 'clean';
}

/** An owed part's key in [StepLoadParts]. */
type PartKey = 'accessory' | 'load';

/**
 * Whether a live frame showing [key]'s value means it is on the motor. The attachment, yes: the daemon only records it
 * (`set_accessory` writes nothing to the motor board), and only once it is set, so its frames show what it holds and no
 * write of it is ever in flight. A weight, no: the daemon shows a weight's target before its write returns, and that
 * write can still fail and put the previous one back, so only its own load_applied confirms it.
 */
function shownIsSet(key: PartKey): boolean {
  return key === 'accessory';
}

/** Neither part. */
function neither(): Record<PartKey, boolean> {
  return { accessory: false, load: false };
}

/** What a live reading shows on the motor: its attachment and its weight ([weightOf]); null where unknown. */
interface OnMotor {
  accessory: string | null;
  weight: string | null;
}

/** Which of [parts] a reading [onMotor] shows the motor holding something other than (a known value). */
function differsOnMotor(parts: StepLoadParts, onMotor: OnMotor | null): Record<PartKey, boolean> {
  if (onMotor === null) return neither();
  return {
    accessory: parts.accessory !== null && onMotor.accessory !== null && onMotor.accessory !== parts.accessory,
    load: parts.load !== null && onMotor.weight !== null && onMotor.weight !== weightOfLoad(parts.load),
  };
}

/** No value known for either part. */
function unknown(): Record<PartKey, string | null> {
  return { accessory: null, load: null };
}

/** Whether [sent] is a delivery with a part still to show on the motor ([SentLoad.awaiting]). */
function isAwaiting(sent: SentLoad | null): boolean {
  return sent !== null && (sent.awaiting.accessory || sent.awaiting.load);
}

interface Owed extends StepLoadParts {
  stepSeq: number;
  /** The first live frame's attachment after this was owed: another one later means someone set one. */
  accessoryBaseline: string | null;
  /** The same for the weight (target, mode, modifier). */
  weightBaseline: string | null;
  /** Not sent before this (the client's clock): see [owedLoadBackoffMs]. */
  notBeforeMs: number;
  /** Since when live frames have read the weight off with the link up, or null: see [OWED_LOAD_SETTLE_MS]. */
  offSinceMs: number | null;
  /** When the last of those frames came: see [OWED_LOAD_MAX_FRAME_GAP_MS]. */
  lastOffMs: number;
  /**
   * The hook's count of messages received on its socket when the newest refusal owed here came. Only a frame
   * received after it (a higher count) can set a baseline, start the settle time or deliver. The socket hands
   * messages over in the order they arrived, so this holds by construction; the check keeps it so.
   */
  refusedAtMessage: number;
  /**
   * The parts dropped since they were owed (a lifter change, a change someone else made), and not owed, sent or
   * picked by the lifter since: what goes out then is only part of it ([OwedFrameResult], [OwedEmptied]).
   */
  dropped: Record<PartKey, boolean>;
}

/**
 * Whether a change left nothing owed of what was owed ([OwedStepLoad.sent], [OwedStepLoad.lifterPicked]): 'clean'
 * when all of it went, was replaced or was set by the lifter, 'partial' when a part of it had been dropped first (a
 * lifter change, a change someone else made) and nothing took its place, so not all of it loaded, 'unconfirmed' when
 * a delivery's part only a frame showed (no load_applied: [SentLoad.outcome]) ended the wait.
 */
export type OwedEmptied = 'clean' | 'partial' | 'unconfirmed' | false;

/** The weight fields of [frame] as one comparable value, or null when any is missing. */
function weightOf(frame: OwedLoadFrame): string | null {
  const { target_weight_lb: target, profile_mode: mode, modifier_pct: modifier } = frame;
  if (typeof target !== 'number' || typeof mode !== 'string' || typeof modifier !== 'number') return null;
  return `${target}|${mode}|${modifier}`;
}

/** The weight [load] asks for, as the frame would show it once loaded ([weightOf]). */
function weightOfLoad(load: WeightLoad): string | null {
  const message = setWeightMessage(load.weightLb, load.mode, load.modifierPct);
  return weightOf({
    target_weight_lb: message.weight_lb,
    profile_mode: message.profile,
    modifier_pct: message.modifier_pct,
  });
}

/**
 * The step load this client owes on server-app. One slot, for the step it was sent for: a step change (the hook's
 * workoutStartSeqRef, bumped by every step change before its load goes out, and not by a lifter switch) drops it,
 * a newer load for the same step replaces the parts it carries, and the lifter's own pick of a part cancels that
 * part. Dropped too on a link loss (this client's socket, the server's daemon link, the motor board link), on a
 * finish, and when a live frame shows the attachment or weight changed since it was owed (someone set one by hand:
 * the kiosk, another client). Its weight is dropped when the active lifter changes.
 */
export class OwedStepLoad {
  private lastSent: SentLoad | null = null;
  private owed: Owed | null = null;
  /** Deliveries of the owed load refused in a row since this client last sent a step load ([owedLoadBackoffMs]). */
  private refusedDeliveries = 0;
  /** What the last live frame with the board link up showed on the motor, or null when none has since a link loss. */
  private onMotor: OnMotor | null = null;
  /** When that frame came (the client's clock): see [OWED_LOAD_FRESH_MS]. */
  private onMotorAtMs = 0;
  /** Whether the last live frame said its daemon answers a flagged load with `load_applied` ([OwedLoadFrame]). */
  private loadAcks = false;
  /** How the last [refused] ended a delivery's wait, until [takeRefusalEnd] reads it. */
  private refusalEnd: OwedFrameResult = null;
  /** The ids a delivery's parts name ([SentLoad.request]): this client's, never repeated. */
  private readonly requestPrefix = `owed-${Math.random().toString(36).slice(2, 10)}`;
  private requestCount = 0;

  /** What is owed now, or null. */
  get current(): StepLoadParts | null {
    return this.owed === null ? null : { accessory: this.owed.accessory, load: this.owed.load };
  }

  /**
   * The screen moved from step [fromSeq] to [toSeq] with nothing to change on the motor (side 1 to side 2 of a set):
   * what was sent or is owed for the one is for the other.
   */
  stepKept(fromSeq: number, toSeq: number): void {
    if (this.lastSent !== null && this.lastSent.stepSeq === fromSeq) this.lastSent.stepSeq = toSeq;
    if (this.owed !== null && this.owed.stepSeq === fromSeq) this.owed.stepSeq = toSeq;
  }

  /**
   * A step load went out flagged ([accessory], [load]) for step [stepSeq] at [nowMs]. Owed parts of another step are
   * dropped; for the same step (a lifter switch's weight) only the parts it carries are replaced. A refusal coming
   * back now answers this one, or, for a part it doesn't carry, the same step's load sent before it. Returns whether
   * that left nothing owed of what was owed ([OwedEmptied]; another step's is 'clean': that step is no longer shown).
   */
  sent(accessory: AccessoryType | null, load: WeightLoad | null, stepSeq: number, nowMs: number): OwedEmptied {
    let emptied: OwedEmptied = false;
    // What this send replaced of what is owed for the same step: whether that left nothing owed is said once it is
    // the last send ([afterOwed] reads the parts it keeps).
    let replacedOwed = false;
    if (this.owed !== null) {
      if (this.owed.stepSeq !== stepSeq) {
        this.owed = null;
        emptied = 'clean';
      } else {
        if (accessory !== null) this.replacePart(this.owed, 'accessory');
        if (load !== null) this.replacePart(this.owed, 'load');
        replacedOwed = true;
      }
    }
    const before = this.lastSent !== null && this.lastSent.stepSeq === stepSeq ? this.lastSent : null;
    const wasAwaiting = isAwaiting(this.lastSent);
    // A fresh reading showing the motor holding something other than a part sent is seen to differ already: a frame
    // showing the part later shows it land. With none fresh, only a frame after this send can show that.
    const freshOnMotor = nowMs - this.onMotorAtMs >= 0 && nowMs - this.onMotorAtMs <= OWED_LOAD_FRESH_MS;
    const sent: SentLoad = {
      accessory,
      load,
      stepSeq,
      atMs: { accessory: nowMs, load: nowMs },
      delivery: false,
      dropped: neither(),
      seen: neither(),
      differed: differsOnMotor({ accessory, load }, freshOnMotor ? this.onMotor : null),
      awaiting: neither(),
      prior: unknown(),
      outcome: { accessory: null, load: null },
      request: { accessory: null, load: null },
    };
    if (before !== null) {
      // A part this one doesn't carry is still the earlier send's (a lifter switch's weight leaves the step's
      // attachment out): a refusal of it coming back answers that send.
      if (accessory === null) this.keepPart(before, sent, 'accessory');
      if (load === null) this.keepPart(before, sent, 'load');
    }
    this.lastSent = sent;
    this.refusedDeliveries = 0;
    if (replacedOwed) emptied = this.emptied();
    // A delivery still to show on the motor, all of it replaced now, with nothing owed: its notice goes too, unless a
    // part this one doesn't carry ended without loading.
    if (emptied === false && this.owed === null && wasAwaiting && !isAwaiting(sent)) emptied = emptiedByWaitEnd(sent);
    return emptied;
  }

  /**
   * The daemon (or the server for it) refused this client's last [part] with [code], while step [stepSeq] is shown;
   * [messageSeq]: the count of messages received on the socket, this one included. ENGAGED: the part this client
   * sent last is owed, if it was sent for the step still shown and within [OWED_LOAD_REFUSAL_MATCH_MS], unless a live
   * frame showed it on the motor ('applied': the last one, as a refused load changed nothing, so a step that keeps
   * the weight, refused anyway because the weight is on; or any since it was sent that showed it land, after a fresh
   * reading showed something else: the refusal is then someone else's), and the last live frame is fresh
   * ([OWED_LOAD_FRESH_MS]): with none fresh, the server may have refused it for not knowing the daemon's state, and
   * the motor may hold something else by now, so it is owed, and a new frame showing it settles it. A delivery
   * refused that way is owed again (only part of the step's load still, if it was), after [owedLoadBackoffMs], until [OWED_LOAD_MAX_REFUSED_DELIVERIES] of them were refused in a row: then
   * everything owed is given up. LINK_LOST: nothing is owed across a link loss, so everything owed is dropped.
   */
  refused(part: OwedPart, code: unknown, stepSeq: number, nowMs: number, messageSeq: number): OwedRefusal {
    this.refusalEnd = null;
    if (code === 'LINK_LOST') {
      this.clear();
      return false;
    }
    if (code !== 'ENGAGED') return false;
    const sent = this.lastSent;
    if (sent === null || sent.stepSeq !== stepSeq) return false;
    const key: PartKey = part === 'set_accessory' ? 'accessory' : 'load';
    const age = nowMs - sent.atMs[key];
    if (age < 0 || age > OWED_LOAD_REFUSAL_MATCH_MS) return false;
    // Each part sent answers one refusal: a second refusal of the same part names nothing of this client's.
    if (sent.accessory === null && key === 'accessory') return false;
    if (sent.load === null && key === 'load') return false;
    // Its own load_applied answered it already ([applied]): this refusal can't be that request's, and the part loaded,
    // however old the last frame is. Retired from matching, so it is never owed again: a refusal that comes during a
    // telemetry stall must not put this load back over whatever someone sets next.
    if (sent.request[key] !== null && sent.seen[key] && !sent.awaiting[key] && sent.outcome[key] === null) {
      if (key === 'accessory') sent.accessory = null;
      else sent.load = null;
      return 'applied';
    }
    const fresh = this.onMotor !== null && nowMs - this.onMotorAtMs >= 0 && nowMs - this.onMotorAtMs <= OWED_LOAD_FRESH_MS;
    if (fresh && (sent.seen[key] || this.isOnMotor(sent, key))) {
      // Still awaited: a part that waits for its load_applied, which no frame lands ([frame]). With it on the motor
      // and this refusal its answer, nothing is left to wait for. (A frame showing it ended any other's wait.)
      const awaited = sent.awaiting[key];
      // Seen land, but the motor shows something else now: someone else changed it since, which stands.
      const showsNow = this.isOnMotor(sent, key);
      // An attachment a frame shows is on the motor ([shownIsSet]): nothing is unconfirmed about it.
      const shownSet = showsNow && shownIsSet(key);
      if (awaited) {
        sent.awaiting[key] = false;
        // Refused, so this request's own write never ran: only the frame shows the value (someone else's write, which
        // may still be in flight and fail), so it isn't known to have loaded, and no load_applied will say it did.
        if (!shownSet) sent.outcome[key] = 'unconfirmed';
        // That ended the wait with nothing owed: said at once ([takeRefusalEnd]), as [frame] says it for a part shown.
        if (!isAwaiting(sent) && this.owed === null) this.refusalEnd = endOfWait(sent);
      }
      if (key === 'accessory') sent.accessory = null;
      else sent.load = null;
      if (awaited || shownSet || !showsNow) return 'applied';
      // Otherwise (a step load, not a delivery, or a delivery's part only a frame showed) nothing is owed, as the
      // motor shows the value, but only a frame shows it: what the motor held before this send, or someone else's
      // write still in flight that can fail. Frames don't tell them apart (a daemon shows a write's target before the
      // write returns, and a write takes as long as it takes), so it fails closed: unconfirmed. Kept on the send, so
      // with the rest of the step's load still owed or awaited, how that ends says it (a delivery keeps the outcome
      // of a part it doesn't carry): the owed notice isn't replaced meanwhile ('applied': nothing to tell now).
      sent.outcome[key] = 'unconfirmed';
      return this.owed !== null || isAwaiting(sent) ? 'applied' : 'unconfirmed';
    }
    // Answered: a refused part of a delivery is owed again (or given up), not awaited on the motor. Only a part the
    // delivery itself sent counts toward its backoff, not one kept from an earlier send it didn't carry.
    const deliveryRefused = sent.delivery && sent.awaiting[key];
    sent.awaiting[key] = false;
    if (deliveryRefused) {
      this.refusedDeliveries += 1;
      sent.delivery = false;
      if (this.refusedDeliveries >= OWED_LOAD_MAX_REFUSED_DELIVERIES) {
        // Given up: the other part of that delivery, if refused too, isn't owed either.
        this.owed = null;
        this.lastSent = null;
        return false;
      }
    }
    if (this.owed !== null && this.owed.stepSeq !== stepSeq) this.owed = null;
    if (this.owed === null) {
      this.owed = {
        accessory: null,
        load: null,
        stepSeq,
        accessoryBaseline: null,
        weightBaseline: null,
        notBeforeMs: 0,
        offSinceMs: null,
        lastOffMs: 0,
        refusedAtMessage: messageSeq,
        // A refused delivery that was only part of the step's load still is.
        dropped: { ...sent.dropped },
      };
    }
    this.owed.refusedAtMessage = Math.max(this.owed.refusedAtMessage, messageSeq);
    this.owed.offSinceMs = null;
    if (key === 'accessory') {
      this.owed.accessory = sent.accessory;
      this.owed.accessoryBaseline = null;
      sent.accessory = null;
    } else {
      this.owed.load = sent.load;
      this.owed.weightBaseline = null;
      sent.load = null;
    }
    this.owed.notBeforeMs = Math.max(this.owed.notBeforeMs, nowMs + owedLoadBackoffMs(this.refusedDeliveries));
    return 'owed';
  }

  /**
   * A live reading of the command daemon ([isCommandDaemonReading]: its relayed frame or a `daemon_decision`)
   * arrived while step [stepSeq] is shown. [linkUp]: this client's socket is open and the server
   * says its daemon link is up. [messageSeq]: the count of messages received on the socket, this frame included.
   * Only a live frame (never the server's cached snapshot) counts. One showing the motor board link down drops
   * everything owed and forgets the load sent, as a LINK_LOST refusal does. What a live frame with the board link up
   * shows on the motor is kept: a refused part it shows needn't be owed ([refused]: 'applied'). With nothing owed,
   * a frame showing all of a delivery's awaited parts on the motor says it loaded ([OwedFrameResult] delivered).
   * A frame showing a third value for an awaited part (neither what the delivery asked for nor what the motor held
   * when it went out: someone else's change landed) ends that wait too, and the delivery then didn't all load
   * (dropped 'changed').
   *
   * For the owed load, only a frame received after the newest refusal owed here counts: one received before it is
   * ignored, whatever it reads. It drops the owed load when the step changed, or when it shows an owed part's
   * attachment or weight changed since the first such frame (that part only). One showing what an owed part asks
   * for, the first such frame included, leaves nothing to send for it (set by someone else, or on the motor already
   * when a stale reading owed it). It sends the owed load once such frames have read the weight off (false, not missing), outside
   * Stock mode, with the link up, for [OWED_LOAD_SETTLE_MS] (any other frame, or a gap over
   * [OWED_LOAD_MAX_FRAME_GAP_MS], starts that again), and the backoff passed. Sent once: what goes out is
   * owed again only if it is refused again ([refused]).
   */
  frame(
    frame: OwedLoadFrame,
    stepSeq: number,
    linkUp: boolean,
    nowMs: number,
    messageSeq: number
  ): OwedFrameResult {
    if (frame.snapshot === true) return null;
    if (frame.link_lost === true) return this.clear() ? { dropped: 'link' } : null;
    const accessory = typeof frame.accessory === 'string' ? frame.accessory : null;
    const weight = weightOf(frame);
    this.onMotor = { accessory, weight };
    this.onMotorAtMs = nowMs;
    this.loadAcks = frame.load_acks === true;
    const sent = this.lastSent;
    let waitEnded = false;
    if (sent !== null) {
      const awaited = isAwaiting(sent);
      for (const key of ['accessory', 'load'] as const) {
        if (this.isOnMotor(sent, key)) {
          // A part that names a request lands only on its load_applied ([applied]): the daemon shows a weight's
          // target while its write is still in flight, and puts the previous one back if the write fails.
          if (sent.request[key] !== null && sent.awaiting[key]) continue;
          // Shown after something else: it landed. Shown with nothing else seen since the send, it may be what the
          // motor held before the daemon took it, so a refusal coming later can still be this send's. Either way only
          // a frame showed it (no load_applied): a weight isn't confirmed; an attachment is set ([shownIsSet]).
          if (sent.differed[key]) sent.seen[key] = true;
          if (sent.awaiting[key] && !shownIsSet(key)) sent.outcome[key] = 'unconfirmed';
          sent.awaiting[key] = false;
          continue;
        }
        const shown = key === 'accessory' ? accessory : weight;
        if (shown !== null) sent.differed[key] = true;
        if (sent.awaiting[key] && sent.prior[key] !== null && shown !== null && shown !== sent.prior[key]) {
          sent.awaiting[key] = false;
          sent.outcome[key] = 'changed';
        }
      }
      waitEnded = awaited && !isAwaiting(sent);
    }
    const owed = this.owed;
    if (owed === null) {
      if (!waitEnded || sent === null) return null;
      return endOfWait(sent);
    }
    if (owed.stepSeq !== stepSeq) {
      this.owed = null;
      return { dropped: 'step' };
    }
    if (messageSeq <= owed.refusedAtMessage) return null;
    if (owed.accessory !== null) {
      if (accessory === owed.accessory) {
        // On the motor already (set by someone, or there when a stale reading owed it): nothing left to send.
        this.replacePart(owed, 'accessory');
        this.shownOnly('accessory');
      } else if (owed.accessoryBaseline === null) {
        owed.accessoryBaseline = accessory;
      } else if (accessory !== owed.accessoryBaseline) {
        // Someone set another one: dropped.
        owed.accessory = null;
        owed.dropped.accessory = true;
      }
    }
    if (owed.load !== null) {
      if (weight !== null && weight === weightOfLoad(owed.load)) {
        this.replacePart(owed, 'load');
        this.shownOnly('load');
      } else if (owed.weightBaseline === null) {
        owed.weightBaseline = weight;
      } else if (weight !== owed.weightBaseline) {
        owed.load = null;
        owed.dropped.load = true;
      }
    }
    const emptied = this.emptied();
    if (emptied === 'partial') return { dropped: 'changed' };
    if (emptied === 'unconfirmed') return { unconfirmed: true };
    // Only an attachment a frame settled can leave it clean ([shownOnly]): someone else set it, nothing is wrong.
    if (emptied === 'clean') return { satisfied: true };
    // Nothing owed now otherwise means a delivery's part is still awaited: the end of its wait says how it ended.
    if (this.owed === null) return null;
    if (!linkUp || frame.weight_enabled !== false || frame.mode === 'STOCK') {
      owed.offSinceMs = null;
      return null;
    }
    if (owed.offSinceMs === null || nowMs - owed.lastOffMs > OWED_LOAD_MAX_FRAME_GAP_MS) owed.offSinceMs = nowMs;
    owed.lastOffMs = nowMs;
    if (nowMs - owed.offSinceMs < OWED_LOAD_SETTLE_MS || nowMs < owed.notBeforeMs) return null;
    const deliver: StepLoadParts = { accessory: owed.accessory, load: owed.load };
    this.owed = null;
    const dropped = { ...owed.dropped };
    const atMs = { accessory: nowMs, load: nowMs };
    const awaiting = { accessory: deliver.accessory !== null, load: deliver.load !== null };
    // What this frame shows the motor holding: a later frame showing something else for a part is someone else's.
    const prior = { accessory, load: weight };
    // This frame is live: a part it shows holding something other than what goes out is seen to differ already.
    const differed = differsOnMotor(deliver, this.onMotor);
    // With a daemon that answers it, each part names a request its load_applied echoes.
    const requests: StepLoadRequests = {
      accessory: this.loadAcks && deliver.accessory !== null ? this.nextRequest() : null,
      load: this.loadAcks && deliver.load !== null ? this.nextRequest() : null,
    };
    const delivery: SentLoad = {
      ...deliver,
      stepSeq,
      atMs,
      delivery: true,
      dropped,
      seen: neither(),
      differed,
      awaiting,
      prior,
      outcome: { accessory: null, load: null },
      request: { ...requests },
    };
    // A part this delivery doesn't carry, sent for the same step and not answered yet (a lifter switch's weight sent
    // while the attachment was owed), is still that send's: its refusal coming back after this still answers it.
    const before = sent !== null && sent.stepSeq === stepSeq ? sent : null;
    if (before !== null && deliver.accessory === null && before.accessory !== null) {
      this.keepPart(before, delivery, 'accessory');
    }
    if (before !== null && deliver.load === null && before.load !== null) this.keepPart(before, delivery, 'load');
    // How a part it doesn't carry ended for the same step still stands (it didn't load).
    if (before !== null && deliver.accessory === null) delivery.outcome.accessory = before.outcome.accessory;
    if (before !== null && deliver.load === null) delivery.outcome.load = before.outcome.load;
    this.lastSent = delivery;
    return { deliver, partial: owed.dropped.accessory || owed.dropped.load, requests };
  }

  /** Whether the last live reading said the daemon answers each flagged load with load_applied (`load_acks`). */
  get answersLoads(): boolean {
    return this.loadAcks;
  }

  /**
   * The daemon answered a flagged [command] naming [request] with `load_applied`: its write returned, so it is on the
   * motor. If that is a part of the delivery this client awaits, it loaded (and a refusal of it coming later is
   * someone else's). With all of it answered or shown and nothing owed, says how the wait ended, as [frame] does.
   */
  applied(command: unknown, request: unknown): OwedFrameResult {
    const sent = this.lastSent;
    if (sent === null || typeof request !== 'string') return null;
    if (command !== 'set_accessory' && command !== 'set_weight') return null;
    const key: PartKey = command === 'set_accessory' ? 'accessory' : 'load';
    if (sent.request[key] !== request || !sent.awaiting[key]) return null;
    sent.awaiting[key] = false;
    sent.seen[key] = true;
    if (isAwaiting(sent) || this.owed !== null) return null;
    return endOfWait(sent);
  }

  /**
   * How the last [refused] ended a delivery's wait (its 'applied' answer for a part that waited for its
   * load_applied, the rest loaded and nothing owed), or null; read once.
   */
  takeRefusalEnd(): OwedFrameResult {
    const end = this.refusalEnd;
    this.refusalEnd = null;
    return end;
  }

  /**
   * The lifter picked [part] themselves: an owed one is cancelled (and one dropped before stands set), and a
   * delivery no longer awaits it. Returns whether that left nothing owed or awaited ([OwedEmptied]).
   */
  lifterPicked(part: OwedPart): OwedEmptied {
    // A refusal of that part coming back now is the pick's, not the step load's.
    const key: PartKey = part === 'set_accessory' ? 'accessory' : 'load';
    const wasAwaiting = isAwaiting(this.lastSent);
    if (this.lastSent !== null) {
      if (key === 'accessory') this.lastSent.accessory = null;
      else this.lastSent.load = null;
      this.lastSent.awaiting[key] = false;
      // Set by the lifter: however it ended before (dropped before a delivery went out included), it is set now.
      this.lastSent.outcome[key] = null;
      this.lastSent.dropped[key] = false;
    }
    if (this.owed === null) {
      const sent = this.lastSent;
      return wasAwaiting && sent !== null && !isAwaiting(sent) ? emptiedByWaitEnd(sent) : false;
    }
    this.replacePart(this.owed, key);
    return this.emptied();
  }

  /**
   * Another lifter is active: an owed weight was for the one before, so it is dropped. Returns whether that left
   * nothing owed ('partial': the step's weight didn't load, or, when it only ends a delivery's wait for it, the
   * delivery's attachment didn't; 'clean' when the rest of that delivery loaded).
   */
  lifterChanged(): OwedEmptied {
    const wasAwaiting = isAwaiting(this.lastSent);
    if (this.lastSent !== null) {
      this.lastSent.load = null;
      this.lastSent.awaiting.load = false;
    }
    // A delivered weight not shown on the motor yet is no longer awaited (it was the previous lifter's): its notice
    // goes, as it would have once it showed, unless the delivery's attachment ended without loading.
    if (this.owed === null) {
      const sent = this.lastSent;
      return wasAwaiting && sent !== null && !isAwaiting(sent) ? emptiedByWaitEnd(sent) : false;
    }
    if (this.owed.load === null) return false;
    this.owed.load = null;
    this.owed.dropped.load = true;
    return this.emptied();
  }

  /**
   * An error that isn't an `ENGAGED` refusal came while step [stepSeq] is shown: one naming no command (the daemon's
   * for a weight outside its bounds, or `server-app`'s for a weight it can't read), or one naming [part] with another
   * code than `ENGAGED` or `LINK_LOST`. If a delivery of an owed load sent for that step within [OWED_LOAD_REFUSAL_MATCH_MS] still awaits
   * that part (any part, for an error naming none) on the motor, it is taken as that delivery's answer: not loaded,
   * and never sent again. Returns whether it was (the lifter is then told to set it).
   */
  deliveryFailed(part: OwedPart | null, stepSeq: number, nowMs: number): boolean {
    const sent = this.lastSent;
    if (sent === null || sent.stepSeq !== stepSeq) return false;
    let failed = false;
    for (const key of ['accessory', 'load'] as const) {
      if (!sent.awaiting[key]) continue;
      if (part !== null && key !== (part === 'set_accessory' ? 'accessory' : 'load')) continue;
      const age = nowMs - sent.atMs[key];
      if (age < 0 || age > OWED_LOAD_REFUSAL_MATCH_MS) continue;
      sent.awaiting[key] = false;
      sent.outcome[key] = 'failed';
      if (key === 'accessory') sent.accessory = null;
      else sent.load = null;
      failed = true;
    }
    return failed;
  }

  /**
   * A finish or a link loss: nothing is owed, and no refusal coming back later is taken as one of a load sent
   * before. Returns whether something was owed, or a delivery was still to show on the motor.
   */
  clear(): boolean {
    const had = this.owed !== null || isAwaiting(this.lastSent);
    this.owed = null;
    this.lastSent = null;
    this.refusedDeliveries = 0;
    this.onMotor = null;
    // Not known for the next link's daemon until its first live frame says so ([answersLoads]).
    this.loadAcks = false;
    return had;
  }

  /** Whether the last live frame showed [key] of [sent] on the motor. */
  private isOnMotor(sent: SentLoad, key: PartKey): boolean {
    if (this.onMotor === null) return false;
    if (key === 'accessory') return sent.accessory !== null && this.onMotor.accessory === sent.accessory;
    if (sent.load === null || this.onMotor.weight === null) return false;
    return this.onMotor.weight === weightOfLoad(sent.load);
  }

  /** [key] of the same step's earlier send [before] stands in [sent], which doesn't carry it. */
  private keepPart(before: SentLoad, sent: SentLoad, key: PartKey): void {
    if (key === 'accessory') sent.accessory = before.accessory;
    else sent.load = before.load;
    sent.atMs[key] = before.atMs[key];
    sent.seen[key] = before.seen[key];
    sent.differed[key] = before.differed[key];
    sent.dropped[key] = before.dropped[key];
    sent.awaiting[key] = before.awaiting[key];
    sent.prior[key] = before.prior[key];
    sent.outcome[key] = before.outcome[key];
    sent.request[key] = before.request[key];
  }

  /**
   * A frame showed owed [key] on the motor, which settled it: this client's part was refused, so that is someone
   * else's value. An attachment is then set ([shownIsSet]): nothing to note. A weight may be a target whose write is
   * still in flight and can fail (from any daemon: a load_applied answers only its own sender), so the last send's
   * part isn't known to be on the motor ([SentLoad.outcome]), however the rest of its wait then ends. Leaves one that
   * failed or someone else changed as it was.
   */
  private shownOnly(key: PartKey): void {
    const sent = this.lastSent;
    if (shownIsSet(key)) return;
    if (sent !== null && sent.outcome[key] === null) sent.outcome[key] = 'unconfirmed';
  }

  /** [key] of [owed] is no longer owed, and not dropped either: something newer (or the lifter) took its place. */
  private replacePart(owed: Owed, key: PartKey): void {
    if (key === 'accessory') owed.accessory = null;
    else owed.load = null;
    owed.dropped[key] = false;
  }

  /** A request id for a delivery's part ([SentLoad.request]). */
  private nextRequest(): string {
    this.requestCount += 1;
    return `${this.requestPrefix}-${this.requestCount}`;
  }

  /** If nothing is left owed, the slot is emptied and says how ([OwedEmptied]). */
  private emptied(): OwedEmptied {
    const owed = this.owed;
    if (owed === null || owed.accessory !== null || owed.load !== null) return false;
    this.owed = null;
    if (owed.dropped.accessory || owed.dropped.load) return 'partial';
    return this.afterOwed();
  }

  /**
   * Nothing is owed any more, and nothing of it was dropped: how that ends, with the last send (always for the step
   * owed: a send for another step drops what is owed first). A part of it that failed or that someone else changed means not all of it loaded ('partial'), one only
   * a frame showed (no load_applied) isn't known to have loaded ('unconfirmed'), and one still awaited ends with its
   * wait instead (false: [frame] or [applied] says how, with nothing owed).
   */
  private afterOwed(): OwedEmptied {
    const sent = this.lastSent;
    if (sent === null) return 'clean';
    if (isAwaiting(sent)) return false;
    const end = waitEnd(sent);
    if (end === 'failed' || end === 'changed') return 'partial';
    return end === 'unconfirmed' ? 'unconfirmed' : 'clean';
  }
}
