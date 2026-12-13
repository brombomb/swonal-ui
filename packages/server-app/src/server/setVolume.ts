/**
 * A logged set's volume, counting the lighter reps an assist (Spotter, Burnout) gave it.
 * `repsCompleted` holds the full-weight reps only; `assistedReps` / `assistedVolumeLb` the lighter
 * reps and their volume, each at the lowest weight measured during the rep. Null = not measured
 * (older sets, sets logged without the split). Mirrors the kiosk's `SetVolume`.
 */
import { MAX_WEIGHT_LB } from './utils/units';

/** Most reps one set holds, full-weight and lighter together (the logging cap). */
export const MAX_SET_REPS = 500;

/** Lighter reps as saved: within 0 and what the cap leaves after `repsCompleted`. */
export function clampAssistedReps(assistedReps: number | null | undefined, repsCompleted: number): number | null {
  if (assistedReps == null || !Number.isFinite(assistedReps)) return null;
  return Math.min(Math.max(Math.trunc(assistedReps), 0), Math.max(MAX_SET_REPS - repsCompleted, 0));
}

/**
 * The lighter reps' volume, within 0 and `assistedReps` x `weightLb` (no lighter rep weighs more
 * than the set's weight). Null without both values or for a value that isn't a number.
 */
export function clampAssistedVolumeLb(
  weightLb: number,
  assistedReps: number | null | undefined,
  assistedVolumeLb: number | null | undefined
): number | null {
  if (assistedReps == null || assistedVolumeLb == null || !Number.isFinite(assistedVolumeLb)) return null;
  return Math.min(Math.max(assistedVolumeLb, 0), Math.max(assistedReps * weightLb, 0));
}

/**
 * A synced set's stored lighter-reps volume: capped by `assistedReps` x the machine's top weight, not by
 * the set's weight, which a peer may have edited since. Every engine then stores the same value, and
 * `setVolumeLb` caps it by the set's weight when it counts it.
 */
export function clampStoredAssistedVolumeLb(
  assistedReps: number | null | undefined,
  assistedVolumeLb: number | null | undefined
): number | null {
  return clampAssistedVolumeLb(MAX_WEIGHT_LB, assistedReps, assistedVolumeLb);
}

/** The lighter-reps columns as stored for a set of `weightLb` x `repsCompleted`, clamped as above. */
export function assistedColumns(
  weightLb: number,
  repsCompleted: number,
  input: { assistedReps?: number | null; assistedVolumeLb?: number | null }
): { assistedReps: number | null; assistedVolumeLb: number | null } {
  const assistedReps = clampAssistedReps(input.assistedReps, repsCompleted);
  return { assistedReps, assistedVolumeLb: clampAssistedVolumeLb(weightLb, assistedReps, input.assistedVolumeLb) };
}

/** The lighter-reps columns for a synced set: reps as above, volume as `clampStoredAssistedVolumeLb`. */
export function syncedAssistedColumns(
  repsCompleted: number,
  input: { assistedReps?: number | null; assistedVolumeLb?: number | null }
): { assistedReps: number | null; assistedVolumeLb: number | null } {
  const assistedReps = clampAssistedReps(input.assistedReps, repsCompleted);
  return { assistedReps, assistedVolumeLb: clampStoredAssistedVolumeLb(assistedReps, input.assistedVolumeLb) };
}

/** The lighter reps' volume a set counts: of the lighter reps the rep cap leaves after `repsCompleted`, each at most `weightLb`. */
export function countedAssistedVolumeLb(
  weightLb: number,
  repsCompleted: number,
  assistedReps: number | null | undefined,
  assistedVolumeLb: number | null | undefined
): number | null {
  return clampAssistedVolumeLb(weightLb, clampAssistedReps(assistedReps, repsCompleted), assistedVolumeLb);
}

/** The set's volume: full-weight reps x `weightLb` (to 0.1 lb), plus the lighter reps' counted volume. */
export function setVolumeLb(
  weightLb: number,
  repsCompleted: number,
  assistedReps: number | null = null,
  assistedVolumeLb: number | null = null
): number {
  const counted = countedAssistedVolumeLb(weightLb, repsCompleted, assistedReps, assistedVolumeLb) ?? 0;
  return Math.round(weightLb * repsCompleted * 10) / 10 + counted;
}
