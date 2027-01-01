import { z } from 'zod';
import { MAX_WEIGHT_LB, MIN_WEIGHT_LB } from './utils/units';

/**
 * How long a set and the break before it took, as the kiosk measured it (its `model/SetTiming.kt`). Stored as sent
 * in SetLog.timingJson; null = not measured. Nothing here is ever worked out from other data.
 */
const seconds = z.number().min(0).nullish();
export const SetTimingSchema = z.object({
  workSec: seconds,
  pausedSec: seconds,
  repsSec: seconds,
  breakSec: seconds,
  plannedBreakSec: z.number().int().min(0).max(3600000).nullish(),
  breakKind: z.enum(['setup', 'rest']).nullish(),
  /** Which weight the full-weight reps were done at, in order; only when it changed in the set. */
  parts: z
    .array(z.object({ weightLb: z.number().min(0).max(500), reps: z.number().int().min(0).max(500) }))
    .max(50)
    .nullish(),
});
export type SetTiming = z.infer<typeof SetTimingSchema>;

export function parseSetTiming(json: string | null | undefined): SetTiming | null {
  if (!json || json.length > 4000) return null;
  try {
    const parsed = SetTimingSchema.safeParse(JSON.parse(json));
    // Nothing measured in it is the same as none
    return parsed.success && Object.values(parsed.data).some((v) => v != null) ? parsed.data : null;
  } catch {
    return null;
  }
}

/** The column for a set sent by a kiosk: only what reads as timing, else null. */
export function storedSetTiming(json: string | null | undefined): string | null {
  const timing = parseSetTiming(json);
  return timing ? JSON.stringify(timing) : null;
}

export interface WeightPart {
  weightLb: number;
  reps: number;
}

/** A logged set's `weightParts`: which weight its reps were done at, when it changed during the set. */
export const WeightPartsSchema = z
  .array(z.object({ weightLb: z.number().min(MIN_WEIGHT_LB).max(MAX_WEIGHT_LB), reps: z.number().int().min(1).max(500) }))
  .max(50);

/**
 * How a set whose weight changed partway is saved: at its lightest weight, which every rep was done at or above, with
 * the volume really lifted. So a record, or a reader that doesn't know the parts, never sees reps at a weight they
 * weren't done at. Null unless the weight changed. `parts` is null when all `reps` logged are at one weight after all
 * (the others corrected away): that one is the set's, not the one it ended at. Mirrors the kiosk's `MixedWeightSet`.
 */
export function mixedWeightSet(
  parts: readonly WeightPart[] | null | undefined,
  reps: number
): { weightLb: number; volumeLb: number; parts: WeightPart[] | null } | null {
  if (!parts || parts.length < 2) return null;
  // A correction made by hand is taken from, or added to, the end
  const fitted = parts.filter((p) => p.reps > 0).map((p) => ({ ...p }));
  let over = fitted.reduce((n, p) => n + p.reps, 0) - reps;
  while (over > 0 && fitted.length > 0) {
    const last = fitted[fitted.length - 1];
    const taken = Math.min(over, last.reps);
    last.reps -= taken;
    over -= taken;
    if (last.reps === 0) fitted.pop();
  }
  if (over < 0 && fitted.length > 0) fitted[fitted.length - 1].reps -= over;
  if (fitted.length === 0) return null;
  return {
    weightLb: Math.min(...fitted.map((p) => p.weightLb)),
    volumeLb: fitted.reduce((n, p) => n + p.weightLb * p.reps, 0),
    parts: new Set(fitted.map((p) => p.weightLb)).size > 1 ? fitted : null,
  };
}

/** The parts of a stored set, unless it was edited since: they no longer say what it is. */
export function partsOfSet(
  timing: SetTiming | null,
  set: { weightLb: number; repsCompleted: number }
): WeightPart[] | null {
  const parts = timing?.parts;
  if (!parts || parts.length < 2) return null;
  const sameReps = parts.reduce((n, p) => n + p.reps, 0) === set.repsCompleted;
  return sameReps && Math.min(...parts.map((p) => p.weightLb)) === set.weightLb ? parts : null;
}
