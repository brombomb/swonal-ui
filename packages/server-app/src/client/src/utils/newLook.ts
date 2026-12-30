import type { Exercise } from '../types';
import type { WeightLoad } from './motorCommands';
import { sidesOf } from './sidesLabel';

/** Whether left and right should match, so the dial shows the balance: any lift on the bar, or both arms together. */
export const showsBalance = (ex: Pick<Exercise, 'accessory' | 'unilateral' | 'sides'> | null | undefined): boolean =>
  !ex || ex.accessory?.toUpperCase() === 'BAR' || sidesOf(ex) === 'together';

/** Whether the new look is on in this browser (off until it is turned on). */
export const newLookOn = (): boolean =>
  typeof window !== 'undefined' && window.localStorage?.getItem('swonal_new_look') === '1';

/** What a free lift starts at in the new look, as the kiosk's `startsLow`: the lowest weight, never one worked out from records. */
export const lowestLoad = (minLb: number): WeightLoad => ({ weightLb: minLb, mode: 'standard', modifierPct: 0 });

/**
 * The new look's decisions, kept apart from its drawing so they can be tested. Same as the kiosk's `LookLogic.kt`:
 * change both together.
 */

export type LookScreen = 'who' | 'home' | 'free' | 'share' | 'lift';

/** Which screen shows. The weight on always means the dial's, and nothing leaves it until the weight is off. */
export interface LookPlace {
  chosen: LookScreen;
  weightOn: boolean;
  workoutOpen: boolean;
}

export type LookMove =
  | { type: 'weight'; on: boolean }
  | { type: 'workout'; open: boolean }
  | { type: 'go'; screen: LookScreen }
  | { type: 'logIn' }
  | { type: 'logOut' };

export const shownScreen = (p: LookPlace): LookScreen => (p.weightOn ? 'lift' : p.chosen);

export function movePlace(p: LookPlace, move: LookMove): LookPlace {
  switch (move.type) {
    case 'weight':
      if (move.on === p.weightOn) return p;
      // Stays on the dial once the weight is off again: that is where the lifter is. With nobody logged in, back to
      // "Who's lifting?": a handle press refused at the machine reads as on for a moment.
      return { ...p, weightOn: move.on, chosen: move.on && p.chosen !== 'who' ? 'lift' : p.chosen };
    case 'workout':
      if (move.open === p.workoutOpen) return p;
      if (p.chosen === 'who') return { ...p, workoutOpen: move.open };
      return { ...p, workoutOpen: move.open, chosen: move.open ? 'lift' : 'home' };
    case 'go':
      return p.weightOn ? p : { ...p, chosen: move.screen };
    case 'logIn':
      return { ...p, chosen: p.workoutOpen || p.weightOn ? 'lift' : 'home' };
    case 'logOut':
      return p.weightOn ? p : { ...p, chosen: 'who' };
  }
}

export const DIAL_CENTER_R = 80;
export const DIAL_RING_IN_R = 90;
export const DIAL_OFF_R = 130;
export const REENGAGE_WAIT_MS = 700;

/** A press going down turns the weight off anywhere on the dial; it never turns it on. */
export const offOnTouch = (dist: number, weightOn: boolean) => weightOn && dist <= DIAL_OFF_R;

/** A finished press turns the weight on: it began and ended on the centre, and not right after the weight went off. */
export const engages = (beganOnCenter: boolean, endDist: number, msSinceOff: number) =>
  beganOnCenter && endDist <= DIAL_RING_IN_R && msSinceOff > REENGAGE_WAIT_MS;

export const angleOf = (dx: number, dy: number) => (Math.atan2(dy, dx) * 180) / Math.PI;

/** Turning the ring: the weight follows the turn, and never jumps to where the ring was touched. */
export class RingDrag {
  private raw: number;
  private turned = 0;
  value: number;

  constructor(
    start: number,
    private readonly min: number,
    private readonly max: number,
    private readonly step: number,
    private last: number
  ) {
    this.raw = start;
    this.value = start;
  }

  get moved() {
    return this.turned > 3;
  }

  /** True when the weight, on the unit's own steps, changed. */
  moveTo(angle: number): boolean {
    let d = angle - this.last;
    while (d > 180) d -= 360;
    while (d < -180) d += 360;
    this.last = angle;
    this.turned += Math.abs(d);
    this.raw = Math.min(this.max, Math.max(this.min, this.raw + (d / 360) * this.max));
    const next = Math.min(this.max, Math.max(this.min, Math.round(this.raw / this.step) * this.step));
    if (!this.moved || next === this.value) return false;
    this.value = next;
    return true;
  }
}

type Cable = { position: number; velocity: number };
type Point = { l: number; r: number; vl: number; vr: number };

/** Each point becomes the highest (or lowest) within [reach] of it. */
const widen = (v: number[], reach: number, pick: (a: number, b: number) => number): number[] =>
  reach === 0 ? v : v.map((_, i) => v.slice(Math.max(0, i - reach), i + reach + 1).reduce(pick));

/**
 * One arm's line as it is drawn: the points without the steps the motor's readings come in, as LookCurve does on the
 * machine. For the picture only: every number shown or saved comes from the readings themselves.
 */
export function smoothLine(v: number[], perPoint: number, speed: boolean): number[] {
  let line = v;
  if (speed) {
    // A pull's speed drops out for a few frames when the cable's steps are small: fill those gaps, then drop lone blips.
    const gap = Math.round(3 / perPoint);
    const blip = Math.round(2 / perPoint);
    const high = (a: number, b: number) => Math.max(a, b);
    const low = (a: number, b: number) => Math.min(a, b);
    line = widen(widen(widen(widen(line, gap, high), gap, low), blip, low), blip, high);
  }
  // Average with the neighbours, nearer ones counting more. Before the set is zero, after it the last point.
  const width = (speed ? 3.5 : 2.2) / perPoint;
  const reach = Math.max(1, Math.ceil(2.5 * width));
  const weights = Array.from({ length: 2 * reach + 1 }, (_, k) => Math.exp(-((k - reach) ** 2) / (2 * width * width)));
  const total = weights.reduce((a, b) => a + b, 0);
  return line.map((_, i) => {
    let sum = 0;
    for (let j = -reach; j <= reach; j++) if (i + j >= 0) sum += weights[j + reach] * line[Math.min(i + j, line.length - 1)];
    return sum / total;
  });
}

/** How far and how fast each arm pulled through the set: on screen only, never saved. */
export class SetTrace {
  static readonly CAP = 600;
  points: Point[] = [];
  private perPoint = 1; // frames each point stands for
  private held = { n: 0, vl: 0, vr: 0 }; // the frames of the point being filled
  private base: { l: number; r: number } | null = null;
  private prev = { l: 0, r: 0 };
  private pull = { l: false, r: false };
  private last = { l: 0, r: 0 };
  peakRange = 0;
  peakSpeed = 0;

  reset() {
    this.points = [];
    this.perPoint = 1;
    this.held = { n: 0, vl: 0, vr: 0 };
    this.base = null;
    this.pull = { l: false, r: false };
    this.peakRange = 0;
    this.peakSpeed = 0;
  }

  add(left: Cable, right: Cable) {
    const l = left.position;
    const r = right.position;
    if (!this.base) {
      this.base = { l, r };
      this.prev = { l, r };
      this.last = { l, r };
    }
    this.base = { l: Math.min(this.base.l, l), r: Math.min(this.base.r, r) };
    // Which way is taken from the last 0.15 cm of movement, however many frames that took: a slow pull counts too.
    if (Math.abs(l - this.prev.l) > 0.15) {
      this.pull.l = l > this.prev.l;
      this.prev.l = l;
    }
    if (Math.abs(r - this.prev.r) > 0.15) {
      this.pull.r = r > this.prev.r;
      this.prev.r = r;
    }
    const p: Point = {
      l: l - this.base.l,
      r: r - this.base.r,
      // The pull only: the way back stays at zero, so a rep is one hump.
      vl: this.pull.l && l >= this.last.l ? Math.abs(left.velocity) : 0,
      vr: this.pull.r && r >= this.last.r ? Math.abs(right.velocity) : 0,
    };
    this.last = { l, r }; // the way back stops counting at once
    this.peakRange = Math.max(this.peakRange, p.l, p.r);
    this.peakSpeed = Math.max(this.peakSpeed, p.vl, p.vr);
    const held = { n: this.held.n + 1, vl: Math.max(this.held.vl, p.vl), vr: Math.max(this.held.vr, p.vr) };
    if (held.n < this.perPoint) {
      this.held = held;
      return;
    }
    this.held = { n: 0, vl: 0, vr: 0 };
    this.points.push({ ...p, vl: held.vl, vr: held.vr });
    if (this.points.length > SetTrace.CAP) this.halve();
  }

  private halve() {
    const half: Point[] = [];
    for (let i = 0; i < this.points.length; i += 2) {
      const a = this.points[i];
      const b = this.points[i + 1] ?? a; // an odd one out is kept as it is
      half.push({ l: Math.max(a.l, b.l), r: Math.max(a.r, b.r), vl: Math.max(a.vl, b.vl), vr: Math.max(a.vr, b.vr) });
    }
    this.points = half;
    this.perPoint *= 2;
  }

  /**
   * SVG paths of the left and right arm across [w] x [h], on one scale. The width is at least ten seconds, so a first
   * rep isn't stretched.
   */
  paths(speed: boolean, w: number, h: number): [string, string] {
    if (this.points.length < 2) return ['', ''];
    const left = smoothLine(this.points.map((p) => (speed ? p.vl : p.l)), this.perPoint, speed);
    const right = smoothLine(this.points.map((p) => (speed ? p.vr : p.r)), this.perPoint, speed);
    const top = Math.max(...left, ...right);
    if (top <= 0) return ['', ''];
    const dx = w / (Math.max(this.points.length, 300 / this.perPoint) - 1);
    const path = (line: number[]) =>
      line.map((v, i) => `${i ? 'L' : 'M'}${(i * dx).toFixed(2)} ${(h - 1.5 - (v / top) * (h - 3)).toFixed(2)}`).join('');
    return [path(left), path(right)];
  }
}

/** The rest clock past zero: how long over the planned rest it is, until the next lift. A rest skipped early has no "over". */
export class RestOver {
  private left = 0;
  private since: number | null = null;

  /** Seconds over, or -1 while resting or with no rest behind it. [remaining] is the rest left now. */
  see(remaining: number, nowMs: number): number {
    if (remaining > 0) this.since = null;
    else if (this.left > 0 && this.left <= 2) this.since = nowMs;
    this.left = remaining;
    return this.since === null ? -1 : Math.floor((nowMs - this.since) / 1000);
  }

  end() {
    this.left = 0;
    this.since = null;
  }
}

export const MOVEMENTS = ['Push', 'Pull', 'Legs', 'Core'] as const;

export function movementOf(ex: Pick<Exercise, 'name' | 'muscleGroup'>): string {
  const name = ex.name.toLowerCase();
  switch (ex.muscleGroup) {
    case 'Chest':
    case 'Shoulders':
      return /rear delt|face pull|reverse fly/.test(name) ? 'Pull' : 'Push';
    case 'Back':
      return 'Pull';
    case 'Core':
      return 'Core';
    case 'Legs':
    case 'Legs / Posterior':
      return 'Legs';
    case 'Arms':
      return /curl|bicep/.test(name) ? 'Pull' : 'Push';
    default:
      return '';
  }
}

export const bodyParts = (all: Array<Pick<Exercise, 'muscleGroup'>>) =>
  Array.from(new Set(all.map((e) => e.muscleGroup).filter(Boolean))).sort();

export function pickExercises<T extends Pick<Exercise, 'name' | 'muscleGroup' | 'muscleGroups'>>(
  all: T[],
  movement: string | null,
  part: string | null,
  query: string
): T[] {
  const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
  return all
    .filter(
      (e) =>
        (!movement || movementOf(e) === movement) &&
        (!part || e.muscleGroup === part || !!e.muscleGroups?.includes(part)) &&
        words.every((w) => e.name.toLowerCase().includes(w))
    )
    .sort((a, b) => a.name.localeCompare(b.name));
}
