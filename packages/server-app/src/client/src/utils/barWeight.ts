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
import {
  ABSOLUTE_MAX_PER_CABLE_LB,
  formatDisplayWeight,
  KG_TO_LB,
  machineMaxLb,
  MIN_WEIGHT_LB,
  motorTopLb,
  stepDisplayWeight,
  type WeightUnit,
} from './units';

/** Per-arm weight limits in lb. */
export interface WeightLimits {
  minLb: number;
  maxLb: number;
}

/** What a stored weight (a routine step) may hold per arm: 5-200 lb (units.ts STORED_MAX_WEIGHT_LB), not the motor's top. */
export const PER_ARM_LIMITS: WeightLimits = { minLb: 5, maxLb: 200 };

/**
 * The motor's per-arm range now: 5 lb to the machine's per-cable top (units.ts machineMaxLb, on the motor's 0.1 lb
 * grid: motorTopLb; 100 on a Tonal 1). The default for what goes to the motor (keypad, steppers, voice), as
 * stepDisplayWeight's top is.
 */
export function machinePerArmLimits(): WeightLimits {
  return { minLb: MIN_WEIGHT_LB, maxLb: motorTopLb() };
}

/**
 * The most a Smart Bar move may total on any Tonal, whatever range it is given: twice the most any model takes per
 * cable (ABSOLUTE_MAX_PER_CABLE_LB, a Tonal 2's 125 lb), 250 lb. Same as the kiosk's `BarWeight.MAX_TOTAL_LB`. A
 * ceiling only: the bar's range is twice the per-cable range it is given, the machine's range
 * ([machinePerArmLimits]) follows the model's own top, and a stored bar weight is held to the machine's too
 * ([storedBarPerArmLimits]), so a bar move tops out at twice the machine's: 200 lb on a Tonal 1, 250 on a Tonal 2.
 */
export const MAX_BAR_TOTAL_LB = 2 * ABSOLUTE_MAX_PER_CABLE_LB;

/**
 * The per-arm range a stored Smart Bar weight (a routine step) can hold: the stored range ([PER_ARM_LIMITS]) held to
 * the machine's per-cable top ([machineMaxLb] from the last /health reply; a Tonal 1's 100 lb without one), so a bar
 * move saves at most the machine's bar total: 200 lb on a Tonal 1, 250 on a Tonal 2 (Kevin 12-20). Same as the
 * kiosk's `BarWeight.storedPerArmLimits`. Handle moves keep [PER_ARM_LIMITS] itself (200 per arm).
 */
export function storedBarPerArmLimits(machineMax: number = machineMaxLb()): WeightLimits {
  return barPerArmLimits({ minLb: PER_ARM_LIMITS.minLb, maxLb: Math.min(PER_ARM_LIMITS.maxLb, machineMax) });
}

/**
 * The routine builder's weight input range for a Smart Bar move, as typed in [unit]: [storedBarPerArmLimits] as bar
 * totals, kg ends as the dial rounds them. 10-200 lb (4.5-90.5 kg) on a Tonal 1, 10-250 lb (4.5-113.5 kg) on a Tonal 2.
 */
export function storedBarInputRange(unit: WeightUnit, machineMax: number = machineMaxLb()): { min: number; max: number } {
  const perArm = storedBarPerArmLimits(machineMax);
  return { min: shownWeight(perArm.minLb, unit, true), max: shownWeight(perArm.maxLb, unit, true) };
}

/** The per-arm range on a bar move: [limits] (by default the machine's), its top held to half of [MAX_BAR_TOTAL_LB]. */
export function barPerArmLimits(limits: WeightLimits = machinePerArmLimits()): WeightLimits {
  const top = Math.min(limits.maxLb, MAX_BAR_TOTAL_LB / 2);
  return { minLb: Math.min(limits.minLb, top), maxLb: top };
}

/** The fields of an exercise the rule reads. */
export type BarMoveFields = Pick<Exercise, 'accessory' | 'unilateral'> & Partial<Pick<Exercise, 'sides' | 'place'>>;

/**
 * Whether [exercise] is a Smart Bar move: accessory BAR and both arms together. Null/unknown: false, and so is a
 * move done off the Tonal: its weight is the barbell's as picked up and logged, never one arm's.
 */
export function isBarMove(exercise: BarMoveFields | null | undefined): boolean {
  if (!exercise || exercise.place === 'off-tonal') return false;
  const accessory = typeof exercise.accessory === 'string' ? exercise.accessory.trim().toUpperCase() : '';
  return accessory === 'BAR' && sidesOf(exercise) === 'together';
}

/** Whether the exercise with [exerciseId] in [exercises] is a bar move; an id not found is not. */
export function isBarExerciseId(
  exercises: readonly (BarMoveFields & { id: string })[],
  exerciseId: string | null | undefined,
  retained?: BarMoveFields | null
): boolean {
  if (!exerciseId) return isBarMove(retained);
  const current = exercises.find((e) => e.id === exerciseId);
  // The catalog's own entry when it has one (another client may have changed the move since a record was read);
  // [retained], the move a historical record carries, for one the catalog no longer lists (a PR-only move deleted).
  return current ? isBarMove(current) : isBarMove(retained);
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

/**
 * The range a lifter sees (labels, keypad, builder): on a bar move the bar's per-arm range ([barPerArmLimits]) x 2,
 * so 10-200 lb total on a Tonal 1, 10-250 on a Tonal 2.
 */
export function shownLimits(limits: WeightLimits, bar: boolean): WeightLimits {
  if (!bar) return limits;
  const perArm = barPerArmLimits(limits);
  return { minLb: perArm.minLb * 2, maxLb: perArm.maxLb * 2 };
}

/** The dial's range line on a bar move: "10–200 LB TOTAL" / "4.5–90.5 KG TOTAL" (kg ends as the dial rounds them). */
export function barRangeLabel(unit: WeightUnit, limits: WeightLimits = machinePerArmLimits()): string {
  const total = shownLimits(limits, true);
  return `${formatDisplayWeight(total.minLb, unit)}–${formatDisplayWeight(total.maxLb, unit)} ${unit} TOTAL`;
}

/**
 * The per-arm lb for a shown [value] typed or spoken in [unit].
 *
 * Not a bar move: exactly what was sent before (kg converted to lb; the send path rounds and clamps).
 * Bar move: the total in lb, rounded down to a whole lb, halved (so the 0.5 lb per-arm grid), then kept within
 * the bar's per-arm range ([barPerArmLimits] of [limits]: the machine's per-cable top, 100 lb on a Tonal 1). 2 x the result never exceeds the typed total, except a total under 2 x the minimum, which goes up to
 * the minimum as any typed weight does. A value that is not a finite number gives NaN: callers check value > 0.
 */
export function perArmFromShown(
  value: number,
  unit: WeightUnit,
  bar: boolean,
  limits: WeightLimits = machinePerArmLimits()
): number {
  const lb = unit === 'KG' ? value * KG_TO_LB : value;
  if (!bar) return lb;
  if (!Number.isFinite(lb)) return NaN;
  const totalLb = Math.floor(lb + 1e-9);
  return clamp(totalLb / 2, onGrid(barPerArmLimits(limits)));
}

/**
 * [range] with its ends moved inward onto the 0.5 lb per-arm grid, so a weight clamped to it stays on the grid: a
 * machine's per-cable top is on the motor's 0.1 lb grid (60.3), and a bar entry clamped to it would store 60.3.
 * [range] itself when its ends are on the grid already, or when no grid point lies inside it. Same as the kiosk's
 * `BarWeight.onGrid`.
 */
export function onGrid(range: WeightLimits): WeightLimits {
  const lo = Math.ceil(range.minLb * 2 - 1e-9) / 2;
  const hi = Math.floor(range.maxLb * 2 + 1e-9) / 2;
  return lo > hi ? range : { minLb: lo, maxLb: hi };
}

/**
 * The per-arm lb a routine step stores for [value], typed in [unit] as the builder field shows it (the bar total on a
 * bar move). A bar move: [currentPerArmLb] (the step's weight, null for none) while [value] is still the number the
 * field showed, so an untouched weight is kept exactly (20 lb per arm shows as 18 KG TOTAL; 18 again keeps 20, not
 * 19.5); else [perArmFromShown] within the stored bar range ([storedBarPerArmLimits]). Not a bar move: null, the
 * caller's own conversion. Same as the kiosk's `BarWeight.routineStepPerArmFromEntry`.
 */
export function routineStepBarPerArmFromEntry(
  value: number,
  unit: WeightUnit,
  currentPerArmLb: number | null | undefined,
  machineMax: number = machineMaxLb()
): number {
  if (currentPerArmLb != null && Number.isFinite(currentPerArmLb) && shownWeight(currentPerArmLb, unit, true) === value) {
    return currentPerArmLb;
  }
  return perArmFromShown(value, unit, true, storedBarPerArmLimits(machineMax));
}

/**
 * The per-arm lb after a stepper press of [delta] (in [unit]: 1/5 lb or 0.5/2.5 kg).
 *
 * Not a bar move: exactly stepDisplayWeight. Bar move: the step moves the shown total (as the dial shows it, kg to
 * 0.5), the result goes back through perArmFromShown, and a press always moves the way it points (kg rounding can
 * leave an up step where it was: then +0.5 lb per arm), within the bar's per-arm range ([barPerArmLimits]) on the
 * 0.5 lb grid ([onGrid]); a weight above that grid's top (60.3 under a 60.3 machine top) comes down to it (60) on
 * any press, as one above the bar's top does.
 */
export function stepPerArm(
  currentPerArmLb: number,
  delta: number,
  unit: WeightUnit,
  bar: boolean,
  limits: WeightLimits = machinePerArmLimits()
): number {
  if (!bar) return stepDisplayWeight(currentPerArmLb, delta, unit);
  const shown = shownWeight(currentPerArmLb, unit, true);
  let next = perArmFromShown(shown + delta, unit, true, { minLb: -Infinity, maxLb: Infinity });
  if (delta > 0 && next <= currentPerArmLb) next = Math.floor(currentPerArmLb * 2) / 2 + 0.5;
  if (delta < 0 && next >= currentPerArmLb) next = Math.ceil(currentPerArmLb * 2) / 2 - 0.5;
  return clamp(next, onGrid(barPerArmLimits(limits)));
}

function clamp(lb: number, limits: WeightLimits): number {
  return Math.min(limits.maxLb, Math.max(limits.minLb, lb));
}
