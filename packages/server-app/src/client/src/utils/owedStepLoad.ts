import type { AccessoryType } from '../types';
import type { WeightLoad } from './motorCommands';

// On server-app (the home-server setup) a step's attachment and weight go out as a flagged set_accessory and
// set_weight, which are refused while the weight is on. A part refused that way is owed here and sent again, once,
// on the first live telemetry frame that reads the weight off with the motor link up (AGENTS.md section 2.2: never
// on a frame replayed from the server's cache, one sent while the board link is down, or one read before a link
// drop). It goes out flagged again, so the daemon still refuses it if the weight came on meanwhile. Unlike the
// kiosk, a set with reps counted holds nothing: the lifter moved the step on themselves. A kiosk that serves the
// page owes its step loads itself (step_load), so this is used only where step loads go out flagged.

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

/** What a frame did to the owed load: sent it, dropped it (and why), or nothing. */
export type OwedFrameResult =
  | { deliver: StepLoadParts }
  | { dropped: 'link' | 'changed' | 'step' }
  | null;

/**
 * The wait before an owed load whose delivery was refused goes out again: 1 s, doubling per refused delivery in a
 * row, up to 30 s. The first delivery waits for nothing. A daemon that refuses every flagged load while its frames
 * read the weight off (a disengage it hasn't confirmed) would otherwise get it on every frame, 30 times a second.
 */
export function owedLoadBackoffMs(refusedDeliveries: number): number {
  return refusedDeliveries <= 0 ? 0 : Math.min(1000 * 2 ** (refusedDeliveries - 1), 30_000);
}

interface SentLoad extends StepLoadParts {
  /** The step it was sent for (the hook's workoutStartSeqRef). */
  stepSeq: number;
  /** Whether it was a delivery of an owed load (its refusal then backs off). */
  delivery: boolean;
}

interface Owed extends StepLoadParts {
  stepSeq: number;
  /** The first live frame's attachment after this was owed: another one later means someone set one. */
  accessoryBaseline: string | null;
  /** The same for the weight (target, mode, modifier). */
  weightBaseline: string | null;
  /** Not sent before this (the client's clock): see [owedLoadBackoffMs]. */
  notBeforeMs: number;
}

/** The weight fields of [frame] as one comparable value, or null when any is missing. */
function weightOf(frame: OwedLoadFrame): string | null {
  const { target_weight_lb: target, profile_mode: mode, modifier_pct: modifier } = frame;
  if (typeof target !== 'number' || typeof mode !== 'string' || typeof modifier !== 'number') return null;
  return `${target}|${mode}|${modifier}`;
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

  /** What is owed now, or null. */
  get current(): StepLoadParts | null {
    return this.owed === null ? null : { accessory: this.owed.accessory, load: this.owed.load };
  }

  /**
   * A step load went out flagged ([accessory], [load]) for step [stepSeq]. Owed parts of another step are dropped;
   * for the same step (a lifter switch's weight) only the parts it carries are replaced. A refusal coming back now
   * answers this one.
   */
  sent(accessory: AccessoryType | null, load: WeightLoad | null, stepSeq: number): void {
    if (this.owed !== null) {
      if (this.owed.stepSeq !== stepSeq) {
        this.owed = null;
      } else {
        if (accessory !== null) this.owed.accessory = null;
        if (load !== null) this.owed.load = null;
        this.dropIfEmpty();
      }
    }
    this.lastSent = { accessory, load, stepSeq, delivery: false };
    this.refusedDeliveries = 0;
  }

  /**
   * The daemon (or the server for it) refused this client's last [part] with [code], while step [stepSeq] is shown.
   * ENGAGED: the part this client sent last is owed, if it was sent for the step still shown. LINK_LOST: nothing is
   * owed across a link loss, so everything owed is dropped. Returns whether the part is owed now.
   */
  refused(part: OwedPart, code: unknown, stepSeq: number, nowMs: number): boolean {
    if (code === 'LINK_LOST') {
      this.clear();
      return false;
    }
    if (code !== 'ENGAGED') return false;
    const sent = this.lastSent;
    if (sent === null || sent.stepSeq !== stepSeq) return false;
    // Each part sent answers one refusal: a second refusal of the same part names nothing of this client's.
    if (part === 'set_accessory') {
      if (sent.accessory === null) return false;
    } else if (sent.load === null) {
      return false;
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
      };
    }
    if (part === 'set_accessory') {
      this.owed.accessory = sent.accessory;
      this.owed.accessoryBaseline = null;
      sent.accessory = null;
    } else {
      this.owed.load = sent.load;
      this.owed.weightBaseline = null;
      sent.load = null;
    }
    if (sent.delivery) {
      this.refusedDeliveries += 1;
      sent.delivery = false;
    }
    this.owed.notBeforeMs = Math.max(this.owed.notBeforeMs, nowMs + owedLoadBackoffMs(this.refusedDeliveries));
    return true;
  }

  /**
   * A telemetry frame arrived while step [stepSeq] is shown. [linkUp]: this client's socket is open and the server
   * says its daemon link is up. Only a live frame counts (never the server's cached snapshot). It drops the owed load
   * when the step changed, when it shows the motor board link down, or when it shows an owed part's attachment or
   * weight changed since the first live frame after it was owed. It sends the owed load when it reads the weight off
   * (false, not missing), outside Stock mode, with the link up and the backoff passed. Sent once: what goes out is
   * owed again only if it is refused again ([refused]).
   */
  frame(frame: OwedLoadFrame, stepSeq: number, linkUp: boolean, nowMs: number): OwedFrameResult {
    const owed = this.owed;
    if (owed === null) return null;
    if (owed.stepSeq !== stepSeq) {
      this.owed = null;
      return { dropped: 'step' };
    }
    if (frame.snapshot === true) return null;
    if (frame.link_lost === true) {
      this.clear();
      return { dropped: 'link' };
    }
    const accessory = typeof frame.accessory === 'string' ? frame.accessory : null;
    const weight = weightOf(frame);
    if (owed.accessory !== null) {
      if (owed.accessoryBaseline === null) owed.accessoryBaseline = accessory;
      else if (accessory !== owed.accessoryBaseline) owed.accessory = null;
    }
    if (owed.load !== null) {
      if (owed.weightBaseline === null) owed.weightBaseline = weight;
      else if (weight !== owed.weightBaseline) owed.load = null;
    }
    if (this.dropIfEmpty()) return { dropped: 'changed' };
    if (!linkUp || frame.weight_enabled !== false || frame.mode === 'STOCK' || nowMs < owed.notBeforeMs) return null;
    const deliver: StepLoadParts = { accessory: owed.accessory, load: owed.load };
    this.owed = null;
    this.lastSent = { ...deliver, stepSeq, delivery: true };
    return { deliver };
  }

  /** The lifter picked [part] themselves: an owed one is cancelled. Returns whether that left nothing owed. */
  lifterPicked(part: OwedPart): boolean {
    // A refusal of that part coming back now is the pick's, not the step load's.
    if (this.lastSent !== null) {
      if (part === 'set_accessory') this.lastSent.accessory = null;
      else this.lastSent.load = null;
    }
    if (this.owed === null) return false;
    if (part === 'set_accessory') this.owed.accessory = null;
    else this.owed.load = null;
    return this.dropIfEmpty();
  }

  /** Another lifter is active: an owed weight was for the one before. Returns whether that left nothing owed. */
  lifterChanged(): boolean {
    if (this.lastSent !== null) this.lastSent.load = null;
    if (this.owed === null || this.owed.load === null) return false;
    this.owed.load = null;
    return this.dropIfEmpty();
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
    return had;
  }

  private dropIfEmpty(): boolean {
    if (this.owed !== null && this.owed.accessory === null && this.owed.load === null) {
      this.owed = null;
      return true;
    }
    return false;
  }
}
