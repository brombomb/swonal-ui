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
/**
 * The heaviest weight a routine step, template or logged set holds. Stored data, not the motor's top
 * ([machineMaxLb]): a step above the top is loaded at the top when it goes to the motor, and keeps its weight for a
 * machine with a higher one. Same as the server's MAX_WEIGHT_LB.
 */
export const STORED_MAX_WEIGHT_LB = 200;

/**
 * A routine builder's weight entry [value] in [unit] as the step stores it, in lb: within 5 lb and
 * [STORED_MAX_WEIGHT_LB], a kg entry on the 0.5 lb grid. Not capped at the machine's top: that applies only to what
 * is sent to the motor ([safeBaseWeightLb]), so a 120 lb target saved on a 100 lb machine stays 120.
 */
export function routineStepWeightLb(value: number, unit: WeightUnit): number {
  const lb = unit === 'KG' ? Math.round(value * KG_TO_LB * 2) / 2 : value;
  return Math.min(STORED_MAX_WEIGHT_LB, Math.max(MIN_WEIGHT_LB, lb));
}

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

/**
 * The heaviest base the motor takes under the per-cable top [maxLb]: the largest 0.1 lb value not above it. The
 * daemon sends the base rounded to 0.1 lb and refuses a peak above its maximum, so a base clamped to an owner's
 * 60.06 lb top goes out as 60.0, not 60.06 (which it would round to 60.1 and refuse). A top already on the 0.1 lb
 * grid (60.3, 100, 125) is itself. Same as the server's motorTopLb.
 */
export function motorTopLb(maxLb: number = machineMaxLb()): number {
  const top = Math.floor(maxLb * 10 + 1e-9) / 10;
  // The tolerance can't lift it over the max itself: then the step below.
  return top > maxLb ? (Math.round(top * 10) - 1) / 10 : top;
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

/**
 * The `machine_model` a daemon /health reply reports ("tonal1" / "tonal2"), or null. Also null for a reply with
 * nothing to read, as the per-cable top then falls back to a Tonal 1's ([setMachineMaxFromHealth]).
 */
export function machineModelFromHealth(health: unknown): string | null {
  if (healthUnread(health)) return null;
  const model = (health as Record<string, unknown>).machine_model;
  return typeof model === 'string' ? model : null;
}

// Per cable, each list up to near its machine's own limit. Same numbers as the kiosk's KeypadPresets.
const QUICK_WEIGHTS = {
  tonal1: { LB: [10, 25, 35, 50, 75, 100], KG: [5, 10, 15, 25, 35, 45] },
  tonal2: { LB: [10, 25, 50, 75, 100, 125], KG: [5, 10, 20, 30, 45, 55] },
} as const;

/**
 * The weight keypad's quick weights in [unit]: a Tonal 1's unless [machineModel] is "tonal2". With [barTotal] (a
 * Smart Bar move, utils/barWeight.ts) they are bar totals: twice the per-cable numbers.
 */
export function quickWeights(unit: WeightUnit, machineModel: string | null, barTotal = false): readonly number[] {
  const perCable: readonly number[] = QUICK_WEIGHTS[machineModel === 'tonal2' ? 'tonal2' : 'tonal1'][unit];
  return barTotal ? perCable.map((w) => w * 2) : perCable;
}

/**
 * Whether quick weight [preset] (in [unit]) is within the per-cable top [maxLb], compared in unrounded lb: under a
 * 99 lb top the dial's rounded 45 kg is really 99.2 lb, so it isn't. Same as the kiosk's WeightLimits.fitsMax. An
 * owner's lower cap can put some of a machine's quick weights above it.
 */
export function quickWeightFits(preset: number, unit: WeightUnit, maxLb: number): boolean {
  return (unit === 'KG' ? preset * KG_TO_LB : preset) <= maxLb + 1e-9;
}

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
 * LEFT/RIGHT cable bars show no weight of their own. On a Smart Bar move ([bar]) the dial shows the bar's total (twice
 * the per-cable weight, barWeight.ts), so the line is "Target LB total" / "Applied LB total" instead.
 */
export function dialUnitLabel(weightEnabled: boolean, unit: WeightUnit, bar = false): string {
  return `${weightEnabled ? 'Applied' : 'Target'} ${unit} ${bar ? 'total' : 'per side'}`;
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
    return Math.min(motorTopLb(), Math.max(MIN_WEIGHT_LB, roundedLb));
  }
  const nextLb = Math.round((currentWeightLb + deltaInUnit) * 2) / 2;
  return Math.min(motorTopLb(), Math.max(MIN_WEIGHT_LB, nextLb));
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
 * no more (Units.effectiveModifierPct), so the companion starts from this value (trimmed to the top:
 * cappedModifierPct).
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
 * Base weight to send: on the 0.5 lb grid, within 5 lb and the machine's per-cable top ([maxLb], machineMaxLb: 100
 * on a Tonal 1, 125 on a Tonal 2; a top off the motor's 0.1 lb grid as [motorTopLb] gives it). A mode's extra doesn't lower it: the extra % is trimmed instead
 * ([cappedModifierPct]), as the stock app does. [profile] and [modifierPct] are kept for callers that pass them.
 * Matches the kiosk's Units.clampWeightForDynamicMode (base only; its % trim is Units.capModifierPct).
 */
export function safeBaseWeightLb(
  weightLb: number,
  _profile?: string,
  _modifierPct?: number,
  maxLb: number = machineMaxLb()
): number {
  const top = Math.max(motorTopLb(maxLb), MIN_WEIGHT_LB);
  // At or above the top: the top itself, so a base already capped (60.2 under 60.26) stays 60.2 when sized again.
  if (weightLb >= top - 1e-9) return top;
  return Math.min(top, Math.max(MIN_WEIGHT_LB, Math.round(weightLb * 2) / 2));
}

/**
 * The peak per cable, in lb, the daemon checks for [baseLb] in [profile] at [pct] (its _profile_peak_lb): in tenths
 * of a pound, base = round(base x 10), extra = floor(base x pct / 100 + 0.5), only for a mode that adds load.
 */
function profilePeakLb(baseLb: number, profile: string, pct: number): number {
  const baseTenths = Math.round(baseLb * 10);
  const addsLoad = LOAD_ADDING_MODES.includes(weightPart(profile));
  const modTenths = pct > 0 && addsLoad ? Math.floor((baseTenths * pct) / 100 + 0.5) : 0;
  return (baseTenths + modTenths) / 10;
}

/**
 * The modifier % to send with the base [baseLb] (already as [safeBaseWeightLb] sends it) in [profile] at
 * [modifierPct]: the mode's effective % ([effectiveModifierPct]), trimmed to the largest whole % that keeps both
 * base x (1 + % / 100) and the daemon's peak ([profilePeakLb]) within [maxLb], 0 at the least. A mode that adds no
 * load keeps its effective % (0). Same as the kiosk's Units.capModifierPct and the server's.
 */
export function cappedModifierPct(
  baseLb: number,
  profile: string,
  modifierPct: number,
  maxLb: number = machineMaxLb()
): number {
  const eff = effectiveModifierPct(profile, modifierPct);
  if (!LOAD_ADDING_MODES.includes(weightPart(profile))) return eff;
  for (let p = eff; p > 0; p--) {
    if (baseLb * (1.0 + p / 100.0) <= maxLb && profilePeakLb(baseLb, profile, p) <= maxLb) return p;
  }
  return 0;
}

/**
 * The `set_weight` fields for a load: the base as asked ([safeBaseWeightLb]: 5 lb to the machine's top) and the
 * mode's % trimmed so the peak stays within the top ([cappedModifierPct]), so the daemon checks the same total the
 * lifter gets. Same as the kiosk's weightCommandFor.
 */
export function setWeightCommand(
  weightLb: number,
  profile: string,
  modifierPct: number,
  maxLb: number = machineMaxLb()
): { weight_lb: number; modifier_pct: number } {
  const base = safeBaseWeightLb(weightLb, profile, modifierPct, maxLb);
  return { weight_lb: base, modifier_pct: cappedModifierPct(base, profile, modifierPct, maxLb) };
}

/**
 * A weight load as it went out ([sentWeightLoad]): the base and mode sent, the % sent ([sentPct], trimmed to the top)
 * and the % asked before the trim ([askedPct], the mode's effective one). Same as the kiosk's
 * WeightCommand.askedModifierPct.
 */
export interface SentWeightLoad {
  weightLb: number;
  profile: string;
  sentPct: number;
  askedPct: number;
}

/** What [setWeightCommand] sends for [weightLb] in [profile] at [modifierPct], with the % asked ([SentWeightLoad]). */
export function sentWeightLoad(
  weightLb: number,
  profile: string,
  modifierPct: number,
  maxLb: number = machineMaxLb()
): SentWeightLoad {
  const sent = setWeightCommand(weightLb, profile, modifierPct, maxLb);
  return {
    weightLb: sent.weight_lb,
    profile: profile.toLowerCase(),
    sentPct: sent.modifier_pct,
    askedPct: effectiveModifierPct(profile, modifierPct),
  };
}

/**
 * The % a lifter's own WEIGHT change starts from, as the stock app reuses the asked extra on every weight change (so
 * dialing the base down gives a trimmed extra back): [last]'s asked % while the shown load ([shown], a telemetry
 * frame) still is the last load this client set (same base, mode and sent %), else the % shown. The modifier
 * buttons and a mode change start from the % shown instead; logged sets record what was lifted (telemetry).
 * As the kiosk does with WeightCommand.askedModifierPct.
 */
export function askedPctForShown(
  last: SentWeightLoad | null | ReadonlyArray<SentWeightLoad | null>,
  shown: { target_weight_lb: number; profile_mode: string; modifier_pct: number }
): number {
  // The last loads sent, newest first ([rememberSentLoad]): a send refused or not yet echoed leaves the dial on an
  // earlier one.
  const loads: ReadonlyArray<SentWeightLoad | null> = Array.isArray(last) ? last : [last as SentWeightLoad | null];
  for (const l of loads) {
    if (
      l &&
      shown.target_weight_lb === l.weightLb &&
      String(shown.profile_mode).toLowerCase() === l.profile &&
      shown.modifier_pct === l.sentPct
    ) {
      return l.askedPct;
    }
  }
  return shown.modifier_pct;
}

/** How many distinct loads [rememberSentLoad] keeps. */
export const SENT_LOADS_KEPT = 4;

/**
 * The last [SENT_LOADS_KEPT] distinct loads sent (base, mode and % sent), newest first, after [next] went out: the
 * earlier ones stay matchable for a dial that still shows one of them (a send refused, or several quick sends
 * telemetry hasn't echoed yet). The same load sent again moves to the front with [next]'s asked %.
 */
export function rememberSentLoad(
  loads: ReadonlyArray<SentWeightLoad | null>,
  next: SentWeightLoad
): SentWeightLoad[] {
  const same = (l: SentWeightLoad) =>
    l.weightLb === next.weightLb && l.profile === next.profile && l.sentPct === next.sentPct;
  const earlier = loads.filter((l): l is SentWeightLoad => l !== null && !same(l));
  return [next, ...earlier].slice(0, SENT_LOADS_KEPT);
}

/** The mode's name as the lifter reads it (modePicks' liveModeLabel, which imports this file). */
function modeName(profile: string): string {
  const experimental = EXPERIMENTAL_DYNAMIC_MODES.find((m) => m.id === profile.toLowerCase());
  return experimental ? experimental.label : modeLabel(weightPart(profile));
}

/**
 * What to tell the lifter when [setWeightCommand] sends less than was asked ([askedLb] in [profile] at
 * [modifierPct]), or null when it sends what was asked (a weight under 5 lb goes up to 5, as the dial shows). A base
 * over the machine's top: "185 LB is over the 100 LB per cable limit. Set to 100 LB." (not when the dial shows no
 * change, as in kg's half-kilo steps). A mode's extra trimmed to keep the peak within the top: "Eccentric trimmed to
 * 25% to keep the peak within 100 LB per cable." Both: both sentences. Weights in [unit], as the dial shows them.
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
  const eff = effectiveModifierPct(profile, modifierPct);
  const sent = setWeightCommand(askedLb, profile, modifierPct, maxLb);
  const w = (lb: number) => `${formatDisplayWeight(lb, unit)} ${unit}`;
  // The top as the motor takes it (on its 0.1 lb grid: an owner's 60.06 lb reads 60, as the base it sets).
  const top = motorTopLb(maxLb);
  const parts: string[] = [];
  // Nothing the lifter could see changed (kg's half-kilo steps: 100.5 lb and 100 lb both read 45.5 KG).
  if (sent.weight_lb < asked && w(sent.weight_lb) !== w(asked)) {
    parts.push(`${w(asked)} is over the ${w(top)} per cable limit. Set to ${w(sent.weight_lb)}.`);
  }
  if (sent.modifier_pct < eff) {
    parts.push(`${modeName(profile)} trimmed to ${sent.modifier_pct}% to keep the peak within ${w(top)} per cable.`);
  }
  return parts.length > 0 ? parts.join(' ') : null;
}

/**
 * [weightClampNotice] once per asked/sent load: [lastKey] is the load last told about (null: none, or the last load
 * went out as asked). Returns this load's key ([key]: asked weight and %, sent weight and %; null when it goes out
 * as asked, so the same cut is told again after an uncut load) and the notice to show ([notice], null when there is
 * nothing new to say).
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
  const eff = effectiveModifierPct(profile, modifierPct);
  const sent = setWeightCommand(askedLb, profile, modifierPct, maxLb);
  const key = `${String(profile).toLowerCase()}:${Math.round(askedLb * 2) / 2}@${eff}>${sent.weight_lb}@${sent.modifier_pct}`;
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
