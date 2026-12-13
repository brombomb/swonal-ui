import { type DynamicMode, EXPERIMENTAL_DYNAMIC_MODES } from '../types';
import { ASSISTS, WEIGHT_MODES, assistPart, compose, isComposite, label, weightPart } from './modeCombos';
import { dynamicModeDefaultPct } from './units';

// What a mode pick on the web kiosk or the Companion sends, from the mode the daemon reports now. A weight mode
// replaces the weight part and keeps Spotter or Burnout; Spotter or Burnout turns on beside the weight mode.
// Experimental modes take no assist (their pills send their own mode, as before).

/**
 * Shown instead of sending a combined mode while combining isn't known to work ([canCombineModes] is false): an
 * older daemon refuses one, and a kiosk's /api/daemon/health carries the flag only from a kiosk build that passes it on.
 */
export const COMBINE_UNSUPPORTED_NOTICE = "Spotter or Burnout can't be combined with another mode on this Tonal yet";
/** Shown when Spotter or Burnout is asked for in a mode other than Standard, Eccentric, Chains or Smart Flex. */
export const ASSIST_NOT_COMBINABLE_NOTICE = 'Spotter and Burnout combine only with Standard, Eccentric, Chains or Smart Flex';

/** The mode pills in order: the weight modes, then Spotter and Burnout. */
export const MODE_PILLS = [...WEIGHT_MODES, ...ASSISTS];

/** The set_weight mode and modifier % a pick sends, or the notice shown instead (nothing is sent). */
export type ModePick = { mode: DynamicMode; modifierPct: number } | { notice: string };

/** Whether [mode] is Spotter or Burnout alone (Standard plus the assist). */
export function isAssistMode(mode: string): boolean {
  return (ASSISTS as readonly string[]).includes(mode.toLowerCase());
}

/** Whether [mode], already lower case, is one of the weight modes (Standard, Eccentric, Chains, Smart Flex). */
export const isWeightMode = (mode: string) => (WEIGHT_MODES as readonly string[]).includes(mode);

/** The name shown for a live mode: an experimental mode's label ("Bell + Ecc"), else modeCombos' label. */
export function liveModeLabel(mode: string): string {
  const id = mode.toLowerCase();
  const experimental = EXPERIMENTAL_DYNAMIC_MODES.find((m) => m.id === id);
  return experimental ? experimental.label : label(mode);
}

/** Whether [pill] is lit for the [shown] mode: a weight pill by the weight part, Spotter/Burnout by the assist. */
export function isPillLit(shown: string, pill: string): boolean {
  return isAssistMode(pill) ? assistPart(shown) === pill : weightPart(shown) === pill;
}

/** Whether a combined mode may be sent: /health says `composite_modes: true`, or the daemon reports one now. */
export function canCombineModes(daemonSaysComposite: boolean, currentMode: string): boolean {
  return daemonSaysComposite || isComposite(currentMode);
}

function picked(mode: string, modifierPct: number, canCombine: boolean): ModePick {
  if (isComposite(mode) && !canCombine) return { notice: COMBINE_UNSUPPORTED_NOTICE };
  return { mode: mode as DynamicMode, modifierPct };
}

/**
 * A weight mode picked (Standard included): it replaces the weight part of [current] and keeps its Spotter or
 * Burnout, at the picked mode's default % as before; any other mode is sent lower-cased at its default %. A
 * combined result gets a notice while [canCombine] is false.
 */
export function pickWeightMode(current: string, mode: string, canCombine: boolean): ModePick {
  const weight = mode.toLowerCase();
  const assist = assistPart(current);
  const next = isWeightMode(weight) && assist ? compose(weight, assist) : weight;
  return picked(next, dynamicModeDefaultPct(next), canCombine);
}

/**
 * Spotter or Burnout ([assist]) turned on beside the weight part of [current], keeping its %; [toggle] (a pill
 * tap) turns a lit one off instead. A mode whose weight part isn't Standard, Eccentric, Chains or Smart Flex
 * (experimental, unknown) gets a notice, and so does a combined result while [canCombine] is false.
 */
function pickAssist(
  current: string,
  currentPct: number,
  assist: string,
  toggle: boolean,
  canCombine: boolean
): ModePick {
  const weight = weightPart(current);
  if (!isWeightMode(weight)) return { notice: ASSIST_NOT_COMBINABLE_NOTICE };
  return picked(compose(weight, toggle && assistPart(current) === assist ? null : assist), currentPct, canCombine);
}

/** A mode pill tapped: a weight mode as [pickWeightMode]; Spotter or Burnout turns on, or off when lit. */
export function pillModePick(current: string, currentPct: number, pill: string, canCombine: boolean): ModePick {
  return isAssistMode(pill)
    ? pickAssist(current, currentPct, pill.toLowerCase(), true, canCombine)
    : pickWeightMode(current, pill, canCombine);
}

/**
 * A coach or voice "set_mode", or "Enable Spotter": Spotter or Burnout turns on beside the weight mode (never off);
 * a weight mode (Standard included) replaces the weight part and keeps the assist.
 */
export function coachModePick(current: string, currentPct: number, mode: string, canCombine: boolean): ModePick {
  return isAssistMode(mode)
    ? pickAssist(current, currentPct, mode.toLowerCase(), false, canCombine)
    : pickWeightMode(current, mode, canCombine);
}
