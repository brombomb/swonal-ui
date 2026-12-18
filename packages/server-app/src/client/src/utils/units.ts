import { EXPERIMENTAL_DYNAMIC_MODES } from '../types';
import { label as modeLabel, weightPart } from './modeCombos';

export type WeightUnit = 'LB' | 'KG';

export const LB_TO_KG = 0.45359237;
export const KG_TO_LB = 1 / LB_TO_KG;

/** The lightest weight the motor takes, per cable. */
export const MIN_WEIGHT_LB = 5;
/**
 * The top per cable until the daemon says otherwise: a Tonal 1's (stock's own range for it, and for any model it
 * can't tell). The motor's weight is per cable, so 100 lb here is 200 lb on the bar.
 */
export const MACHINE_MAX_FALLBACK_LB = 100;
/** No per-cable top above this (a Tonal 2's), whatever a daemon reports. */
export const ABSOLUTE_MAX_PER_CABLE_LB = 125;

/** A reported pound value worth reading: a finite number above 0. */
function reportedLb(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : null;
}

/**
 * The per-cable top a daemon /health reply ([health], as /api/daemon/health passes it on) allows, as the kiosk's
 * WeightLimits.fromDaemon reads it: the reported `maximum_resistance_lb`, no higher than the model's own top
 * (`model_max_per_cable_lb`; a daemon that doesn't report one, an older one that still says 200, gets
 * MACHINE_MAX_FALLBACK_LB), never above ABSOLUTE_MAX_PER_CABLE_LB. A value that isn't a finite number above 0, or a
 * top under MIN_WEIGHT_LB, isn't read; with none to read (an offline reply, no reply) it is the fallback.
 */
export function machineMaxFromHealth(health: unknown): number {
  const h = health && typeof health === 'object' ? (health as Record<string, unknown>) : {};
  const modelTop = Math.min(
    reportedLb(h.model_max_per_cable_lb) ?? MACHINE_MAX_FALLBACK_LB,
    ABSOLUTE_MAX_PER_CABLE_LB
  );
  const top = Math.min(reportedLb(h.maximum_resistance_lb) ?? modelTop, modelTop);
  return top >= MIN_WEIGHT_LB ? top : MACHINE_MAX_FALLBACK_LB;
}

let currentMachineMaxLb = MACHINE_MAX_FALLBACK_LB;

/** The per-cable top this client sends to the motor: the last /health reply's ([setMachineMaxFromHealth]). */
export function machineMaxLb(): number {
  return currentMachineMaxLb;
}

/** A /health reply with nothing to read: an error status (null), or the server's `offline` stand-in. */
function healthUnread(health: unknown): boolean {
  return !health || typeof health !== 'object' || (health as Record<string, unknown>).status === 'offline';
}

/**
 * Sets the per-cable top from a /health reply ([machineMaxFromHealth]) and returns it. A reply with nothing to read
 * only ever lowers it (to the fallback at most): an owner's lower cap (say 40 lb) stays through a failed poll.
 */
export function setMachineMaxFromHealth(health: unknown): number {
  currentMachineMaxLb = healthUnread(health)
    ? Math.min(currentMachineMaxLb, MACHINE_MAX_FALLBACK_LB)
    : machineMaxFromHealth(health);
  return currentMachineMaxLb;
}

export function formatDisplayWeight(weightLb: number, unit: WeightUnit, exact = false): number {
  if (unit === 'KG') {
    const kg = weightLb * LB_TO_KG;
    return exact ? Math.round(kg * 10) / 10 : Math.round(kg * 2) / 2;
  }
  return Math.round(weightLb * 10) / 10;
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
    return Math.min(machineMaxLb(), Math.max(MIN_WEIGHT_LB, roundedLb));
  }
  const nextLb = Math.round((currentWeightLb + deltaInUnit) * 2) / 2;
  return Math.min(machineMaxLb(), Math.max(MIN_WEIGHT_LB, nextLb));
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
 * Base weight to send for `profile`: within 5 lb and the machine's per-cable top ([maxLb], machineMaxLb: 100 on a
 * Tonal 1, 125 on a Tonal 2), and lowered when the mode's added percentage (the effective one, see
 * effectiveModifierPct) would take the peak (base x (1 + pct)) over that top, which the daemon refuses.
 * Matches the kiosk's Units.clampWeightForDynamicMode.
 */
export function safeBaseWeightLb(
  weightLb: number,
  profile: string,
  modifierPct: number,
  maxLb: number = machineMaxLb()
): number {
  const clamped = Math.min(maxLb, Math.max(MIN_WEIGHT_LB, Math.round(weightLb * 2) / 2));
  const multiplier = 1 + effectiveModifierPct(profile, modifierPct) / 100;
  return clamped * multiplier > maxLb
    ? Math.max(MIN_WEIGHT_LB, Math.floor((maxLb / multiplier) * 2) / 2)
    : clamped;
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

/**
 * What to tell the lifter when [setWeightCommand] sends less than was asked ([askedLb] in [profile] at
 * [modifierPct]), or null when it sends what was asked (or more: a weight under 5 lb goes up to 5, as the dial
 * shows). Over the machine: "185 LB is over the 100 LB per cable limit. Set to 100 LB." A mode's extra pushing
 * the peak over it: "Eccentric adds 60%, so the weight is 62.5 LB to keep the peak within 100 LB per cable."
 * Weights in [unit], as the dial shows them.
 */
export function weightClampNotice(
  askedLb: number,
  profile: string,
  modifierPct: number,
  unit: WeightUnit,
  maxLb: number = machineMaxLb()
): string | null {
  if (!Number.isFinite(askedLb)) return null;
  const asked = Math.round(askedLb * 2) / 2;
  const pct = effectiveModifierPct(profile, modifierPct);
  const sent = safeBaseWeightLb(askedLb, profile, pct, maxLb);
  if (sent >= asked) return null;
  const w = (lb: number) => `${formatDisplayWeight(lb, unit)} ${unit}`;
  // Nothing the lifter could see changed (kg's half-kilo steps: 100.5 lb and 100 lb both read 45.5 KG).
  if (w(sent) === w(asked)) return null;
  if (asked > maxLb && sent === maxLb) {
    return `${w(asked)} is over the ${w(maxLb)} per cable limit. Set to ${w(sent)}.`;
  }
  // modePicks' liveModeLabel, which imports this file.
  const experimental = EXPERIMENTAL_DYNAMIC_MODES.find((m) => m.id === profile.toLowerCase());
  const name = experimental ? experimental.label : modeLabel(weightPart(profile));
  return `${name} adds ${pct}%, so the weight is ${w(sent)} to keep the peak within ${w(maxLb)} per cable.`;
}

/**
 * [weightClampNotice] once per asked/sent pair: [lastKey] is the pair last told about (null: none, or the last load
 * went out as asked). Returns the pair for this load ([key], null when it goes out as asked, so the same cut is told
 * again after an uncut load) and the notice to show ([notice], null when there is nothing new to say).
 */
export function nextWeightClampNotice(
  lastKey: string | null,
  askedLb: number,
  profile: string,
  modifierPct: number,
  unit: WeightUnit,
  maxLb: number = machineMaxLb()
): { key: string | null; notice: string | null } {
  const notice = weightClampNotice(askedLb, profile, modifierPct, unit, maxLb);
  if (notice === null) return { key: null, notice: null };
  const pct = effectiveModifierPct(profile, modifierPct);
  const key = `${Math.round(askedLb * 2) / 2}>${safeBaseWeightLb(askedLb, profile, pct, maxLb)}`;
  return { key, notice: key === lastKey ? null : notice };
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
