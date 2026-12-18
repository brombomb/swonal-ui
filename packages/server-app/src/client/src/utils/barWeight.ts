/**
 * Smart Bar moves show the weight on the bar, like stock Tonal: twice the per-arm number. Same rules as the
 * kiosk's `model/BarWeight.kt`.
 *
 * Weights are per arm (per cable) everywhere they are stored, synced or sent. Only what a lifter sees and types
 * changes, and only on a bar move: shown = per arm x 2, labelled "total"; a typed or stepped total goes back to per
 * arm halved and rounded DOWN to the 0.5 lb grid, so the load never exceeds what was shown.
 *
 * A bar move is decided by the exercise row (accessory BAR, both sides together), never by the attachment picked or
 * clipped on. Anything unknown (no exercise, another accessory, one side or alternating) is not a bar move.
 */
import type { Exercise } from '../types';
import { sidesOf } from './sidesLabel';
import { formatDisplayWeight, KG_TO_LB, stepDisplayWeight, type WeightUnit } from './units';

/** Per-arm weight limits in lb (the motor's 5-200 lb by default). */
export interface WeightLimits {
  minLb: number;
  maxLb: number;
}

export const PER_ARM_LIMITS: WeightLimits = { minLb: 5, maxLb: 200 };

/** The fields of an exercise the rule reads. */
export type BarMoveFields = Pick<Exercise, 'accessory' | 'unilateral'> & Partial<Pick<Exercise, 'sides'>>;

/** Whether [exercise] is a Smart Bar move: accessory BAR and both arms together. Null/unknown: false. */
export function isBarMove(exercise: BarMoveFields | null | undefined): boolean {
  if (!exercise) return false;
  const accessory = typeof exercise.accessory === 'string' ? exercise.accessory.trim().toUpperCase() : '';
  return accessory === 'BAR' && sidesOf(exercise) === 'together';
}

/** Whether the exercise with [exerciseId] in [exercises] is a bar move; an id not found is not. */
export function isBarExerciseId(
  exercises: readonly (BarMoveFields & { id: string })[],
  exerciseId: string | null | undefined
): boolean {
  if (!exerciseId) return false;
  return isBarMove(exercises.find((e) => e.id === exerciseId));
}

/** 2 on a bar move, else 1. */
export function factor(bar: boolean): number {
  return bar ? 2 : 1;
}

/** The weight a lifter sees, in lb: per arm x 2 on a bar move. Convert to kg with formatDisplayWeight after. */
export function shownLb(perArmLb: number, bar: boolean): number {
  return perArmLb * factor(bar);
}

/** [perArmLb] as shown in [unit] (formatDisplayWeight of the shown lb). */
export function shownWeight(perArmLb: number, unit: WeightUnit, bar: boolean, exact = false): number {
  return formatDisplayWeight(shownLb(perArmLb, bar), unit, exact);
}

/** " total" after a bar move's number ("80 lb total"), else nothing. */
export function totalSuffix(bar: boolean): string {
  return bar ? ' total' : '';
}

/** The unit as a dial or keypad header shows it: "LB" / "KG", or "LB TOTAL" / "KG TOTAL" on a bar move. */
export function unitLabel(unit: WeightUnit, bar: boolean): string {
  return bar ? `${unit} TOTAL` : unit;
}

/** The range a lifter sees (labels, keypad, builder): the per-arm limits x 2 on a bar move. */
export function shownLimits(limits: WeightLimits, bar: boolean): WeightLimits {
  const f = factor(bar);
  return { minLb: limits.minLb * f, maxLb: limits.maxLb * f };
}

/**
 * The per-arm lb for a shown [value] typed or spoken in [unit].
 *
 * Not a bar move: exactly what was sent before (kg converted to lb; the send path rounds and clamps).
 * Bar move: the total in lb, rounded down to a whole lb, halved (so the 0.5 lb per-arm grid), then kept within
 * [limits]. 2 x the result never exceeds the typed total, except a total under 2 x the minimum, which goes up to
 * the minimum as any typed weight does. A value that is not a finite number gives NaN: callers check value > 0.
 */
export function perArmFromShown(
  value: number,
  unit: WeightUnit,
  bar: boolean,
  limits: WeightLimits = PER_ARM_LIMITS
): number {
  const lb = unit === 'KG' ? value * KG_TO_LB : value;
  if (!bar) return lb;
  if (!Number.isFinite(lb)) return NaN;
  const totalLb = Math.floor(lb + 1e-9);
  return clamp(totalLb / 2, limits);
}

/**
 * The per-arm lb after a stepper press of [delta] (in [unit]: 1/5 lb or 0.5/2.5 kg).
 *
 * Not a bar move: exactly stepDisplayWeight. Bar move: the step moves the shown total (as the dial shows it, kg to
 * 0.5), the result goes back through perArmFromShown, and a press always moves the way it points (kg rounding can
 * leave an up step where it was: then +0.5 lb per arm), within [limits].
 */
export function stepPerArm(
  currentPerArmLb: number,
  delta: number,
  unit: WeightUnit,
  bar: boolean,
  limits: WeightLimits = PER_ARM_LIMITS
): number {
  if (!bar) return stepDisplayWeight(currentPerArmLb, delta, unit);
  const shown = shownWeight(currentPerArmLb, unit, true);
  let next = perArmFromShown(shown + delta, unit, true, { minLb: -Infinity, maxLb: Infinity });
  if (delta > 0 && next <= currentPerArmLb) next = Math.floor(currentPerArmLb * 2) / 2 + 0.5;
  if (delta < 0 && next >= currentPerArmLb) next = Math.ceil(currentPerArmLb * 2) / 2 - 0.5;
  return clamp(next, limits);
}

function clamp(lb: number, limits: WeightLimits): number {
  return Math.min(limits.maxLb, Math.max(limits.minLb, lb));
}
