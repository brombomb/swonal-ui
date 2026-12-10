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
 * What a frame did to the owed load: sent it ([partial]: a part of it was dropped since it was owed, by a lifter
 * change or a change someone else made, so not all of it loads), dropped it (and why), found all of it set to what
 * it asks by someone else ([satisfied]: nothing is left to send), or nothing.
 */
export type OwedFrameResult =
  | { deliver: StepLoadParts; partial: boolean }
  | { dropped: 'link' | 'changed' | 'step' }
  | { satisfied: true }
  | null;

/**
 * What a refusal of this client's step load meant ([OwedStepLoad.refused]): the part is owed, or it was on the motor
 * already (a live frame showed it: a step that keeps the weight, say, refused anyway because the weight is on), or
 * it is nothing of this client's step load to owe.
 */
export type OwedRefusal = 'owed' | 'applied' | false;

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
 * The motor messages for [parts], as a step load or an owed load's delivery sends them on server-app: the attachment,
 * then the weight, each flagged require_disengaged, so the daemon refuses them while the weight is on. Nothing else:
 * never an enable, toggle or disable.
 */
export function flaggedStepLoadMessages({ accessory, load }: StepLoadParts): Record<string, unknown>[] {
  const messages: Record<string, unknown>[] = [];
  if (accessory) messages.push(setAccessoryMessage(accessory, true));
  if (load) messages.push(setWeightMessage(load.weightLb, load.mode, load.modifierPct, true));
  return messages;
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
  /** The parts a live frame has shown on the motor since: a refusal of one later isn't this load's. */
  seen: Record<PartKey, boolean>;
}

/** An owed part's key in [StepLoadParts]. */
type PartKey = 'accessory' | 'load';

/** Neither part. */
function neither(): Record<PartKey, boolean> {
  return { accessory: false, load: false };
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
 * lifter change, a change someone else made) and nothing took its place, so not all of it loaded.
 */
export type OwedEmptied = 'clean' | 'partial' | false;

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
  private onMotor: { accessory: string | null; weight: string | null } | null = null;

  /** What is owed now, or null. */
  get current(): StepLoadParts | null {
    return this.owed === null ? null : { accessory: this.owed.accessory, load: this.owed.load };
  }

  /**
   * A step load went out flagged ([accessory], [load]) for step [stepSeq] at [nowMs]. Owed parts of another step are
   * dropped; for the same step (a lifter switch's weight) only the parts it carries are replaced. A refusal coming
   * back now answers this one, or, for a part it doesn't carry, the same step's load sent before it. Returns whether
   * that left nothing owed of what was owed ([OwedEmptied]; another step's is 'clean': that step is no longer shown).
   */
  sent(accessory: AccessoryType | null, load: WeightLoad | null, stepSeq: number, nowMs: number): OwedEmptied {
    let emptied: OwedEmptied = false;
    if (this.owed !== null) {
      if (this.owed.stepSeq !== stepSeq) {
        this.owed = null;
        emptied = 'clean';
      } else {
        if (accessory !== null) this.replacePart(this.owed, 'accessory');
        if (load !== null) this.replacePart(this.owed, 'load');
        emptied = this.emptied();
      }
    }
    const before = this.lastSent !== null && this.lastSent.stepSeq === stepSeq ? this.lastSent : null;
    const sent: SentLoad = {
      accessory,
      load,
      stepSeq,
      atMs: { accessory: nowMs, load: nowMs },
      delivery: false,
      dropped: neither(),
      seen: neither(),
    };
    if (before !== null) {
      // A part this one doesn't carry is still the earlier send's (a lifter switch's weight leaves the step's
      // attachment out): a refusal of it coming back answers that send.
      if (accessory === null) this.keepPart(before, sent, 'accessory');
      if (load === null) this.keepPart(before, sent, 'load');
    }
    this.lastSent = sent;
    this.refusedDeliveries = 0;
    return emptied;
  }

  /**
   * The daemon (or the server for it) refused this client's last [part] with [code], while step [stepSeq] is shown;
   * [messageSeq]: the count of messages received on the socket, this one included. ENGAGED: the part this client
   * sent last is owed, if it was sent for the step still shown and within [OWED_LOAD_REFUSAL_MATCH_MS], unless a live
   * frame showed it on the motor ('applied': the last one, as a refused load changed nothing, so a step that keeps
   * the weight, refused anyway because the weight is on; or any since it was sent: it landed, so the refusal is
   * someone else's). A delivery refused that way is owed again (only part of the step's load still, if it was),
   * after [owedLoadBackoffMs], until [OWED_LOAD_MAX_REFUSED_DELIVERIES] of them were refused in a row: then
   * everything owed is given up. LINK_LOST: nothing is owed across a link loss, so everything owed is dropped.
   */
  refused(part: OwedPart, code: unknown, stepSeq: number, nowMs: number, messageSeq: number): OwedRefusal {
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
    if (sent.seen[key] || this.isOnMotor(sent, key)) {
      if (key === 'accessory') sent.accessory = null;
      else sent.load = null;
      return 'applied';
    }
    if (sent.delivery) {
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
   * shows on the motor is kept: a refused part it shows needn't be owed ([refused]: 'applied').
   *
   * For the owed load, only a frame received after the newest refusal owed here counts: one received before it is
   * ignored, whatever it reads. It drops the owed load when the step changed, or when it shows an owed part's
   * attachment or weight changed since the first such frame (that part only; changed to what it owes, the part is
   * done instead). It sends the owed load once such frames have read the weight off (false, not missing), outside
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
    const sent = this.lastSent;
    if (sent !== null) {
      if (this.isOnMotor(sent, 'accessory')) sent.seen.accessory = true;
      if (this.isOnMotor(sent, 'load')) sent.seen.load = true;
    }
    const owed = this.owed;
    if (owed === null) return null;
    if (owed.stepSeq !== stepSeq) {
      this.owed = null;
      return { dropped: 'step' };
    }
    if (messageSeq <= owed.refusedAtMessage) return null;
    if (owed.accessory !== null) {
      if (owed.accessoryBaseline === null) {
        owed.accessoryBaseline = accessory;
      } else if (accessory !== owed.accessoryBaseline) {
        // Someone set one: what this owes (nothing left to send for it), or another (dropped).
        if (accessory === owed.accessory) {
          this.replacePart(owed, 'accessory');
        } else {
          owed.accessory = null;
          owed.dropped.accessory = true;
        }
      }
    }
    if (owed.load !== null) {
      if (owed.weightBaseline === null) {
        owed.weightBaseline = weight;
      } else if (weight !== owed.weightBaseline) {
        if (weight !== null && weight === weightOfLoad(owed.load)) {
          this.replacePart(owed, 'load');
        } else {
          owed.load = null;
          owed.dropped.load = true;
        }
      }
    }
    const emptied = this.emptied();
    if (emptied === 'partial') return { dropped: 'changed' };
    if (emptied === 'clean') return { satisfied: true };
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
    this.lastSent = { ...deliver, stepSeq, atMs, delivery: true, dropped, seen: neither() };
    return { deliver, partial: owed.dropped.accessory || owed.dropped.load };
  }

  /**
   * The lifter picked [part] themselves: an owed one is cancelled (and one dropped before stands set). Returns
   * whether that left nothing owed ([OwedEmptied]).
   */
  lifterPicked(part: OwedPart): OwedEmptied {
    // A refusal of that part coming back now is the pick's, not the step load's.
    if (this.lastSent !== null) {
      if (part === 'set_accessory') this.lastSent.accessory = null;
      else this.lastSent.load = null;
    }
    if (this.owed === null) return false;
    this.replacePart(this.owed, part === 'set_accessory' ? 'accessory' : 'load');
    return this.emptied();
  }

  /**
   * Another lifter is active: an owed weight was for the one before, so it is dropped. Returns whether that left
   * nothing owed (then always 'partial': the step's weight didn't load).
   */
  lifterChanged(): OwedEmptied {
    if (this.lastSent !== null) this.lastSent.load = null;
    if (this.owed === null || this.owed.load === null) return false;
    this.owed.load = null;
    this.owed.dropped.load = true;
    return this.emptied();
  }

  /**
   * A finish or a link loss: nothing is owed, and no refusal coming back later is taken as one of a load sent
   * before. Returns whether something was owed.
   */
  clear(): boolean {
    const had = this.owed !== null;
    this.owed = null;
    this.lastSent = null;
    this.refusedDeliveries = 0;
    this.onMotor = null;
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
    sent.dropped[key] = before.dropped[key];
  }

  /** [key] of [owed] is no longer owed, and not dropped either: something newer (or the lifter) took its place. */
  private replacePart(owed: Owed, key: PartKey): void {
    if (key === 'accessory') owed.accessory = null;
    else owed.load = null;
    owed.dropped[key] = false;
  }

  /** If nothing is left owed, the slot is emptied and says how ([OwedEmptied]). */
  private emptied(): OwedEmptied {
    const owed = this.owed;
    if (owed === null || owed.accessory !== null || owed.load !== null) return false;
    this.owed = null;
    return owed.dropped.accessory || owed.dropped.load ? 'partial' : 'clean';
  }
}
