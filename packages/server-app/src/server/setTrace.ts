import { z } from 'zod';
import type { SetRep } from './setReps';

/**
 * Both cables' positions through a set, as the kiosk saved them (its `model/CableTrace.kt`): a version, then for each
 * reading what changed since the one before: time in 10 ms, left and right in tenths of the board's unit.
 */
export const MAX_TRACE_JSON = 40_000;
const TraceSchema = z.array(z.number().int().min(-2_000_000).max(2_000_000)).min(7).max(1 + 3 * 2400);

/** Seconds from the set's start, and each arm in the board's unit. */
export interface SetTracePath {
  t: number[];
  left: number[];
  right: number[];
}

export function parseSetTrace(json: string | null | undefined): SetTracePath | null {
  if (!json || json.length > MAX_TRACE_JSON) return null;
  try {
    const read = TraceSchema.safeParse(JSON.parse(json));
    if (!read.success || read.data[0] !== 1 || read.data.length % 3 !== 1) return null;
    const out: SetTracePath = { t: [], left: [], right: [] };
    let [t, l, r] = [0, 0, 0];
    for (let i = 1; i < read.data.length; i += 3) {
      if (read.data[i] < 0) return null;
      t += read.data[i];
      l += read.data[i + 1];
      r += read.data[i + 2];
      out.t.push(t / 100);
      out.left.push(l / 10);
      out.right.push(r / 10);
    }
    return out;
  } catch {
    return null;
  }
}

export const storedSetTrace = (json: string | null | undefined): string | null => (parseSetTrace(json) ? (json as string) : null);

/** How the arms kept together in one rep. Delays in seconds, + = the right arm was later; null = not seen. */
export interface RepLag {
  /** The furthest one arm was ahead of the other at the same moment, in the board's unit. */
  gap: number;
  start: number | null;
  top: number | null;
  bottom: number | null;
}

/** An arm has set off once it is this far up its own way, is at the top this far, and down again at the first. */
const LOW = 0.15;
const HIGH = 0.9;

/** One arm in one rep: how far up its own way it is at each reading, from its own lowest point before its top. */
function armPath(t: number[], x: number[]) {
  const peak = x.indexOf(Math.max(...x));
  const valley = Math.min(...x.slice(0, peak + 1));
  const range = x[peak] - valley;
  /** When it passes [part] of its way going up (or down again after the top), between two readings. */
  const crossing = (part: number, up: boolean): number | null => {
    const level = valley + part * range;
    let from = up ? 1 : peak + 1;
    if (up) for (let i = peak; i > 0; i--) if (x[i - 1] < level) { from = i; break; }
    for (let i = from; i < x.length; i++) {
      if (up ? x[i - 1] < level && x[i] >= level : x[i - 1] > level && x[i] <= level) {
        // A reading stands until the next one: the move began at most one reading earlier
        const began = Math.max(t[i - 1], t[i] - READING_SEC);
        return began + ((level - x[i - 1]) / (x[i] - x[i - 1])) * (t[i] - began);
      }
    }
    return null;
  };
  return { valley, range, crossing };
}

/** The board reads the cables about this often. */
const READING_SEC = 0.13;

/** [next]: when the rep after it starts, whose way up isn't this one's. Null when [rep] isn't in the trace, or only one arm lifted. */
export function repLag(path: SetTracePath, rep: SetRep, still: number, next = Infinity): RepLag | null {
  if (Math.min(rep.leftRange, rep.rightRange) < still * Math.max(rep.leftRange, rep.rightRange) || rep.leftRange <= 0) return null;
  const from = rep.at - 0.3;
  const until = Math.min(rep.at + rep.lift + (rep.top ?? 0) + (rep.lower ?? rep.lift) + 0.2, next);
  const [t, left, right]: number[][] = [[], [], []];
  for (let i = 0; i < path.t.length && path.t[i] <= until; i++) {
    // The reading that stands as the window opens counts too
    if (path.t[i] < from && (path.t[i + 1] ?? Infinity) <= from) continue;
    t.push(path.t[i]);
    left.push(path.left[i]);
    right.push(path.right[i]);
  }
  if (t.length < 4) return null;
  const l = armPath(t, left);
  const r = armPath(t, right);
  if (l.range <= 0 || r.range <= 0) return null;
  const late = (part: number, up: boolean) => {
    const a = l.crossing(part, up);
    const b = r.crossing(part, up);
    return a == null || b == null ? null : b - a;
  };
  return {
    gap: Math.max(...t.map((_, i) => Math.abs(left[i] - l.valley - (right[i] - r.valley)))),
    start: late(LOW, true),
    top: late(HIGH, true),
    bottom: late(LOW, false),
  };
}
