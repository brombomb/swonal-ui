import { weightPart } from '../modeCombos';

export type WeightUnit = 'LB' | 'KG';

export const LB_TO_KG = 0.45359237;
export const KG_TO_LB = 1 / LB_TO_KG;
export const MIN_WEIGHT_LB = 5.0;
/** The heaviest weight a template, routine or logged set may hold. Not the motor's limit: see motorMaxPerCableLb. */
export const MAX_WEIGHT_LB = 200.0;

/** A Tonal 1's limit per cable: the motor's until the daemon's /health reports the machine's. */
export const DEFAULT_MAX_PER_CABLE_LB = 100.0;
/** The most any Tonal is asked for per cable (a Tonal 2's 125 lb), whatever /health says. */
export const MAX_PER_CABLE_LB = 125.0;

function reportedLb(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : null;
}

/**
 * The per-cable top a daemon /health reply allows: the lower of its maximum_resistance_lb and its model's own limit
 * (model_max_per_cable_lb; a Tonal 1's 100 lb when it reports none, as daemons older than per-model limits, which
 * still say 200), never above 125. Same rule as the kiosk's WeightLimits.fromDaemon and the web client's.
 */
export function motorMaxFromHealth(health: unknown): number {
  const h = health && typeof health === 'object' ? (health as Record<string, unknown>) : {};
  const modelTop = Math.min(reportedLb(h.model_max_per_cable_lb) ?? DEFAULT_MAX_PER_CABLE_LB, MAX_PER_CABLE_LB);
  const top = Math.min(reportedLb(h.maximum_resistance_lb) ?? modelTop, modelTop);
  return top >= MIN_WEIGHT_LB ? top : DEFAULT_MAX_PER_CABLE_LB;
}

let currentMotorMaxLb = DEFAULT_MAX_PER_CABLE_LB;

/** The per-cable top the server sends the motor: from the last daemon /health reply it passed on, else 100 lb. */
export function motorMaxPerCableLb(): number {
  return currentMotorMaxLb;
}

/**
 * The heaviest base the motor takes under the per-cable top `maxLb` (default motorMaxPerCableLb()): the largest
 * 0.1 lb value not above it. The daemon sends the base rounded to 0.1 lb and refuses a peak above its maximum, so a
 * base clamped to an owner's 60.06 lb top goes out as 60.0, not 60.06 (which it would round to 60.1 and refuse). A
 * top already on the 0.1 lb grid (60.3, 100, 125) is itself. Same as the web client's motorTopLb.
 */
export function motorTopLb(maxLb: number = motorMaxPerCableLb()): number {
  const top = Math.floor(maxLb * 10 + 1e-9) / 10;
  // The tolerance can't lift it over the max itself: then the step below.
  return top > maxLb ? (Math.round(top * 10) - 1) / 10 : top;
}

/**
 * Tests only: sets the top directly, without motorMaxFromHealth's 125 lb ceiling, for tests written for the 200 lb
 * range before per-model limits (their scenarios are about other things). Reset with noteDaemonHealth(null).
 */
export function setMotorMaxPerCableLbForTest(lb: number): void {
  currentMotorMaxLb = lb;
}

/**
 * Notes a daemon /health reply the server passed on, and returns the top it allows. None (null: an error or no
 * reply) only ever lowers it (to 100 lb at most): an owner's lower cap stays through a failed poll.
 */
export function noteDaemonHealth(health: unknown): number {
  currentMotorMaxLb =
    health && typeof health === 'object'
      ? motorMaxFromHealth(health)
      : Math.min(currentMotorMaxLb, DEFAULT_MAX_PER_CABLE_LB);
  return currentMotorMaxLb;
}

/**
 * Convert canonical pounds (lb) to kilograms (kg), rounded to 0.5 kg increments.
 */
export function lbToKg(weightLb: number): number {
  const rawKg = weightLb * LB_TO_KG;
  return Math.round(rawKg * 2) / 2;
}

/**
 * Convert canonical pounds (lb) to kilograms (kg) rounded to 1 decimal place for live telemetry/volume display.
 */
export function lbToKgExact(weightLb: number): number {
  return Math.round(weightLb * LB_TO_KG * 10) / 10;
}

/**
 * Convert kilograms (kg) into canonical pounds (lb), rounded to 0.5 lb and clamped within motor limits (5-200 lb).
 */
export function kgToLb(weightKg: number, clamp: boolean = true): number {
  const rawLb = weightKg * KG_TO_LB;
  const rounded = Math.round(rawLb * 2) / 2;
  if (!clamp) return rounded;
  return Math.min(MAX_WEIGHT_LB, Math.max(MIN_WEIGHT_LB, rounded));
}

/**
 * Format a canonical pound value into the target display unit.
 */
export function formatWeight(weightLb: number, unit: WeightUnit, exact: boolean = false): number {
  if (unit === 'KG') {
    return exact ? lbToKgExact(weightLb) : lbToKg(weightLb);
  }
  return Math.round(weightLb * 10) / 10;
}

/**
 * Normalize an incoming value in `unit` to canonical pounds (lb).
 */
export function toCanonicalLb(value: number, unit: WeightUnit, clamp: boolean = true): number {
  if (unit === 'KG') {
    return kgToLb(value, clamp);
  }
  const rounded = Math.round(value * 2) / 2;
  if (!clamp) return rounded;
  return Math.min(MAX_WEIGHT_LB, Math.max(MIN_WEIGHT_LB, rounded));
}

/**
 * Calculate Epley 1RM estimate in pounds. A set with no completed reps proves
 * nothing about strength, so it estimates 0.
 */
export function estimateOneRepMaxLb(weightLb: number, reps: number): number {
  if (reps < 1) return 0;
  const raw = reps === 1 ? weightLb : weightLb * (1 + reps / 30);
  return roundHalfEven(raw * 10) / 10;
}

/**
 * Nearest integer, an exact .5 to the even one, as the kiosk rounds the same estimate (Kotlin's
 * `round`, and its SQL in DerivedRecords.kt), so both sides store and show the same 1RM.
 */
function roundHalfEven(x: number): number {
  const floor = Math.floor(x);
  const frac = x - floor;
  if (frac === 0.5) return floor % 2 === 0 ? floor : floor + 1;
  return frac < 0.5 ? floor : floor + 1;
}

/** Modes whose modifier % adds load on top of the base weight (the daemon counts it toward the 200 lb max). */
const LOAD_ADDING_MODES: readonly string[] = [
  'eccentric',
  'chains',
  'smart_flex',
  'bell_eccentric',
  'reverse_chains_eccentric',
  'chains_eccentric',
  'quadratic_eccentric',
  'perturbation',
  'reverse_chains',
  'eccentric_reduction',
];

/** The experimental modes: the daemon takes them only once the owner has opted in, as for a client's `set_weight`. */
const EXPERIMENTAL_SET_MODES: readonly string[] = [
  'bell_eccentric',
  'reverse_chains_eccentric',
  'chains_eccentric',
  'quadratic_eccentric',
  'perturbation',
  'reverse_chains',
  'eccentric_reduction',
];

/** Whether [mode] is an experimental one ([EXPERIMENTAL_SET_MODES]). */
export function isExperimentalSetMode(mode: unknown): boolean {
  return typeof mode === 'string' && EXPERIMENTAL_SET_MODES.includes(mode);
}

/**
 * The modifier % a mode actually uses: 0-100 for Chains, 0-60 for the other load-adding modes, 0 for the rest.
 * A combined mode uses its weight mode's (chains+burnout: as Chains). Same as the web client's effectiveModifierPct
 * and the kiosk's Units.effectiveModifierPct.
 */
export function effectiveModifierPct(mode: string, modifierPct: number): number {
  const pct = Number.isFinite(modifierPct) ? Math.round(modifierPct) : 0;
  const weight = weightPart(mode);
  if (weight === 'chains') return Math.min(100, Math.max(0, pct));
  if (LOAD_ADDING_MODES.includes(weight)) return Math.min(60, Math.max(0, pct));
  return 0;
}

/**
 * The base weight to send: rounded to 0.5 lb within 5 lb and the motor's per-cable top (`maxLb`, default
 * motorMaxPerCableLb(); a top off the motor's 0.1 lb grid as motorTopLb gives it). A mode's extra doesn't lower it: its % is trimmed instead ([cappedModifierPct]), as the
 * stock app does. `mode` and `modifierPct` are kept for callers that pass them. Same as the web client's
 * safeBaseWeightLb and the kiosk's Units.clampWeightForDynamicMode (base only; its % trim is Units.capModifierPct).
 */
export function safeBaseWeightLb(
  weightLb: number,
  _mode?: string,
  _modifierPct?: number,
  maxLb: number = motorMaxPerCableLb()
): number {
  const top = Math.max(motorTopLb(maxLb), MIN_WEIGHT_LB);
  // At or above the top: the top itself, so a base already capped (60.2 under 60.26) stays 60.2 when sized again.
  if (weightLb >= top - 1e-9) return top;
  return Math.min(top, Math.max(MIN_WEIGHT_LB, Math.round(weightLb * 2) / 2));
}

/**
 * The peak per cable, in lb, the daemon checks for `baseLb` in `mode` at `pct` (its _profile_peak_lb): in tenths of
 * a pound, base = round(base x 10), extra = floor(base x pct / 100 + 0.5), only for a mode that adds load.
 */
function profilePeakLb(baseLb: number, mode: string, pct: number): number {
  const baseTenths = Math.round(baseLb * 10);
  const addsLoad = LOAD_ADDING_MODES.includes(weightPart(mode));
  const modTenths = pct > 0 && addsLoad ? Math.floor((baseTenths * pct) / 100 + 0.5) : 0;
  return (baseTenths + modTenths) / 10;
}

/**
 * The modifier % to send with the base `baseLb` (as safeBaseWeightLb sends it) in `mode` at `modifierPct`: the
 * mode's effective % (effectiveModifierPct), trimmed to the largest whole % that keeps both base x (1 + % / 100) and
 * the daemon's peak (profilePeakLb) within `maxLb`, 0 at the least. A mode that adds no load keeps its effective %
 * (0). A routine step's stored % is not changed; only what is sent. Same as the web client's cappedModifierPct and
 * the kiosk's Units.capModifierPct.
 */
export function cappedModifierPct(
  baseLb: number,
  mode: string,
  modifierPct: number,
  maxLb: number = motorMaxPerCableLb()
): number {
  const eff = effectiveModifierPct(mode, modifierPct);
  if (!LOAD_ADDING_MODES.includes(weightPart(mode))) return eff;
  for (let p = eff; p > 0; p--) {
    if (baseLb * (1.0 + p / 100.0) <= maxLb && profilePeakLb(baseLb, mode, p) <= maxLb) return p;
  }
  return 0;
}
