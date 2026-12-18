import { weightPart } from './modeCombos';

export type WeightUnit = 'LB' | 'KG';

export const LB_TO_KG = 0.45359237;
export const KG_TO_LB = 1 / LB_TO_KG;

export function formatDisplayWeight(weightLb: number, unit: WeightUnit, exact = false): number {
  if (unit === 'KG') {
    const kg = weightLb * LB_TO_KG;
    return exact ? Math.round(kg * 10) / 10 : Math.round(kg * 2) / 2;
  }
  return Math.round(weightLb * 10) / 10;
}

/**
 * The line under the kiosk dial's number: "Target LB per side" / "Applied LB per side" (shown uppercase). The weight
 * is what each cable pulls (the motor board's base weight is per cable), on two-handed and one-arm moves alike; the
 * LEFT/RIGHT cable bars show no weight of their own.
 */
export function dialUnitLabel(weightEnabled: boolean, unit: WeightUnit): string {
  return `${weightEnabled ? 'Applied' : 'Target'} ${unit} per side`;
}

export function stepDisplayWeight(
  currentWeightLb: number,
  deltaInUnit: number,
  unit: WeightUnit
): number {
  if (unit === 'KG') {
    const currentKg = formatDisplayWeight(currentWeightLb, 'KG');
    const nextKg = currentKg + deltaInUnit;
    const rawLb = nextKg * KG_TO_LB;
    const roundedLb = Math.round(rawLb * 2) / 2;
    return Math.min(200, Math.max(5, roundedLb));
  }
  const nextLb = Math.round((currentWeightLb + deltaInUnit) * 2) / 2;
  return Math.min(200, Math.max(5, nextLb));
}

/**
 * Modes whose modifier % adds load on top of the base weight (the daemon counts it toward the max).
 * The mode helpers below read a mode in any case, and a combined one by its weight part (weightPart):
 * "chains+burnout" as Chains.
 */
const LOAD_ADDING_MODES = [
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

/** Starting modifier % when switching into a mode (matches the kiosk's Units.dynamicModeDefaultPct). */
export function dynamicModeDefaultPct(mode: string): number {
  return LOAD_ADDING_MODES.includes(weightPart(mode)) ? 25 : 0;
}

/**
 * The lowest modifier % the routine builder and the Companion's live step set for a mode with a modifier
 * (kiosk Units.clampModifierPctForMode).
 */
export const MIN_MODIFIER_PCT = 5;
/** The highest modifier % for Eccentric, Smart Flex and the experimental curve modes (kiosk Units.effectiveModifierPct). */
export const MAX_MODIFIER_PCT = 60;
/** The highest modifier % for Chains (kiosk Units.effectiveModifierPct). */
export const MAX_CHAINS_MODIFIER_PCT = 100;
/** The routine builder's modifier % step up to MAX_MODIFIER_PCT. */
const ROUTINE_MODIFIER_PCT_STEP = 5;
/** The routine builder's modifier % step above MAX_MODIFIER_PCT (Chains only). */
const CHAINS_HIGH_MODIFIER_PCT_STEP = 10;

/**
 * The highest modifier % a mode uses: 100 for Chains, 60 for Eccentric, Smart Flex and the
 * experimental curve modes, 0 for the rest (the caps of the kiosk's Units.effectiveModifierPct).
 */
export function maxModifierPctForMode(mode: string): number {
  const weight = weightPart(mode);
  if (weight === 'chains') return MAX_CHAINS_MODIFIER_PCT;
  return LOAD_ADDING_MODES.includes(weight) ? MAX_MODIFIER_PCT : 0;
}

/** A stored modifier % as a whole number; anything not a finite number counts as 0. */
function wholePct(modifierPct: number): number {
  return Number.isFinite(modifierPct) ? Math.round(modifierPct) : 0;
}

/** A routine step's stored modifier % as the builder shows it: a whole number, 0 or more. */
export function routineModifierPctShown(modifierPct: number): number {
  return Math.max(0, wholePct(modifierPct));
}

/**
 * The modifier % a mode actually uses: 0-60 for Eccentric, Smart Flex, and experimental curve modes,
 * 0-100 for Chains, 0 for the rest. The motor board applies no more than that, and the kiosk sends
 * no more (Units.effectiveModifierPct), so the companion sends this value and sizes the base with it.
 */
export function effectiveModifierPct(mode: string, modifierPct: number): number {
  return Math.min(maxModifierPctForMode(mode), Math.max(0, wholePct(modifierPct)));
}

/**
 * Every modifier % the routine builder offers, lowest first: 5 to 60 in steps of 5, then 70 to 100
 * in steps of 10 (only Chains goes past 60), all within the kiosk's per-mode range
 * (Units.clampModifierPctForMode).
 */
const ROUTINE_MODIFIER_PCT_STEPS: number[] = [
  ...Array.from(
    { length: (MAX_MODIFIER_PCT - MIN_MODIFIER_PCT) / ROUTINE_MODIFIER_PCT_STEP + 1 },
    (_, i) => MIN_MODIFIER_PCT + i * ROUTINE_MODIFIER_PCT_STEP
  ),
  ...Array.from(
    { length: (MAX_CHAINS_MODIFIER_PCT - MAX_MODIFIER_PCT) / CHAINS_HIGH_MODIFIER_PCT_STEP },
    (_, i) => MAX_MODIFIER_PCT + (i + 1) * CHAINS_HIGH_MODIFIER_PCT_STEP
  ),
];

/** The modifier % choices for `mode` in the routine builder: empty for modes without a modifier. */
export function routineModifierPctSteps(mode: string): number[] {
  const maxPct = maxModifierPctForMode(mode);
  return ROUTINE_MODIFIER_PCT_STEPS.filter((pct) => pct <= maxPct);
}

/**
 * The routine builder's next modifier % above `currentPct` for `mode` (a value between two choices goes
 * to the one above it), or null when there is none: at the mode's highest choice or above it, or for a
 * mode without a modifier.
 */
export function raiseRoutineModifierPct(mode: string, currentPct: number): number | null {
  const current = wholePct(currentPct);
  return routineModifierPctSteps(mode).find((pct) => pct > current) ?? null;
}

/**
 * The routine builder's next modifier % below `currentPct` for `mode` (a value between two choices, or
 * above the mode's highest, goes to the one below it), or null when there is none: at the lowest
 * choice or below it, or for a mode without a modifier.
 */
export function lowerRoutineModifierPct(mode: string, currentPct: number): number | null {
  const current = wholePct(currentPct);
  const below = routineModifierPctSteps(mode).filter((pct) => pct < current);
  return below.length > 0 ? below[below.length - 1] : null;
}

/**
 * The live modifier % after the Companion's -5% / +5% step (`delta`): kept within MIN_MODIFIER_PCT and the
 * mode's highest (maxModifierPctForMode, so 100 for Chains with or without an assist), or null when the step
 * would not move it that way, the mode has no modifier, or the current % is not a number.
 */
export function liveModifierPctStep(mode: string, currentPct: number, delta: number): number | null {
  const maxPct = maxModifierPctForMode(mode);
  if (maxPct <= 0) return null;
  const next = Math.max(MIN_MODIFIER_PCT, Math.min(maxPct, currentPct + delta));
  return (delta < 0 ? next < currentPct : next > currentPct) ? next : null;
}

/**
 * The modifier % a routine step gets when the builder switches it to `nextMode`: 0 for modes without a
 * modifier; the mode's default (dynamicModeDefaultPct) when the step had none; else its own, within the
 * new mode's range (5 to maxModifierPctForMode, the kiosk's Units.clampModifierPctForMode): a Chains
 * step at 80% becomes 60% in Eccentric, what the motor command would apply anyway.
 */
export function routineModifierPctForModeChange(nextMode: string, currentPct: number): number {
  const maxPct = maxModifierPctForMode(nextMode);
  if (maxPct <= 0) return 0;
  const current = wholePct(currentPct);
  if (current <= 0) return dynamicModeDefaultPct(nextMode);
  return Math.min(maxPct, Math.max(MIN_MODIFIER_PCT, current));
}

/**
 * Base weight to send for `profile`: within 5-200 lb, and lowered when the mode's added
 * percentage (the effective one, see effectiveModifierPct) would take the total
 * (base x (1 + pct)) over 200 lb, which the daemon refuses.
 * Matches the kiosk's Units.clampWeightForDynamicMode.
 */
export function safeBaseWeightLb(weightLb: number, profile: string, modifierPct: number): number {
  const clamped = Math.min(200, Math.max(5, Math.round(weightLb * 2) / 2));
  const multiplier = 1 + effectiveModifierPct(profile, modifierPct) / 100;
  return clamped * multiplier > 200 ? Math.max(5, Math.floor((200 / multiplier) * 2) / 2) : clamped;
}

/**
 * The `set_weight` fields for a load: the effective modifier % and the base sized with it, so the
 * daemon checks the same total the lifter gets. Same as the kiosk's weightCommandFor.
 */
export function setWeightCommand(
  weightLb: number,
  profile: string,
  modifierPct: number
): { weight_lb: number; modifier_pct: number } {
  const pct = effectiveModifierPct(profile, modifierPct);
  return { weight_lb: safeBaseWeightLb(weightLb, profile, pct), modifier_pct: pct };
}

export function hexToRgba(hex: string, alpha: number): string {
  const clean = hex.replace('#', '');
  const full =
    clean.length === 3
      ? clean
          .split('')
          .map((c) => c + c)
          .join('')
      : clean;
  const num = parseInt(full, 16);
  if (Number.isNaN(num)) return `rgba(0, 240, 255, ${alpha})`;
  const r = (num >> 16) & 255;
  const g = (num >> 8) & 255;
  const b = num & 255;
  return `rgba(${r}, ${g}, ${b}, ${alpha})`;
}

/**
 * Returns crisp #FFFFFF or #07090E text color based on WCAG relative luminance
 * of the active accent color so buttons and badges (e.g. #FF007A vs #CCFF00)
 * always maintain high contrast.
 */
export function getContrastTextColor(hex: string): string {
  const clean = hex.replace('#', '');
  const full =
    clean.length === 3
      ? clean
          .split('')
          .map((c) => c + c)
          .join('')
      : clean;
  const num = parseInt(full, 16);
  if (Number.isNaN(num)) return '#07090E';
  const toLinear = (c: number) => {
    const s = c / 255;
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
  };
  const lum =
    0.2126 * toLinear((num >> 16) & 255) +
    0.7152 * toLinear((num >> 8) & 255) +
    0.0722 * toLinear(num & 255);
  return lum > 0.42 ? '#07090E' : '#FFFFFF';
}
