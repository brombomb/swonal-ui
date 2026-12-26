import { type DynamicMode, EXPERIMENTAL_DYNAMIC_MODES, modeSupportsModifier } from '../types';
import { ASSISTS, WEIGHT_MODES, assistPart, compose, isComposite, label, weightPart } from './modeCombos';
import { dynamicModeDefaultPct } from './units';

// What a mode pick on the web kiosk or the Companion sends, from the mode the daemon reports now. A weight mode
// replaces the weight part and keeps Spotter or Burnout; Spotter or Burnout turns on beside the weight mode.
// Experimental modes take no assist (their pills send their own mode, as before). Where combining isn't available
// (an older daemon, a kiosk build that doesn't pass `composite_modes` on, or an experimental mode shown), every pick
// sends the picked mode alone, as main's buttons did. A full mode string asked for (a combined one) goes as asked.

/** The mode pills in order: the weight modes, then Spotter and Burnout. */
export const MODE_PILLS = [...WEIGHT_MODES, ...ASSISTS];

/** The set_weight mode and modifier % a pick sends. */
export type ModePick = { mode: DynamicMode; modifierPct: number };

/** Whether [mode] is Spotter or Burnout alone (Standard plus the assist). */
export function isAssistMode(mode: string): boolean {
  return (ASSISTS as readonly string[]).includes(mode.toLowerCase());
}

/** Whether [mode], in any case, is one of the weight modes (Standard, Eccentric, Chains, Smart Flex). */
export const isWeightMode = (mode: string) => (WEIGHT_MODES as readonly string[]).includes(mode.toLowerCase());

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

/** [mode], a single one or a combined one asked for, at its default % (as main's buttons sent a single mode). */
const single = (mode: string): ModePick => ({ mode: mode as DynamicMode, modifierPct: dynamicModeDefaultPct(mode) });

/**
 * A weight mode picked (Standard included): where [canCombine], it replaces the weight part of [current] and keeps
 * its Spotter or Burnout; otherwise it goes alone (the assist drops), as before. Any other mode, a combined one
 * included, is sent as asked, lower-cased. All at the sent mode's default %, as before.
 */
export function pickWeightMode(current: string, mode: string, canCombine: boolean): ModePick {
  const weight = mode.toLowerCase();
  const assist = assistPart(current);
  return single(canCombine && isWeightMode(weight) && assist ? compose(weight, assist) : weight);
}

/**
 * Spotter or Burnout ([assist]) turned on beside the weight part of [current], keeping its % (0 for one without a
 * modifier, as before); [toggle] (a pill tap) turns a lit one off instead. Where [canCombine] is false or the
 * weight part isn't Standard, Eccentric, Chains or Smart Flex (experimental, unknown): the assist alone, as before.
 */
function pickAssist(
  current: string,
  currentPct: number,
  assist: string,
  toggle: boolean,
  canCombine: boolean
): ModePick {
  const weight = weightPart(current);
  if (!canCombine || !isWeightMode(weight)) return single(assist);
  const next = compose(weight, toggle && assistPart(current) === assist ? null : assist);
  return { mode: next as DynamicMode, modifierPct: modeSupportsModifier(next) ? currentPct : 0 };
}

/** Whether Spotter or Burnout, picked in the [current] mode, runs beside it rather than in its place ([pickAssist]). */
export function assistAddsToMode(current: string, canCombine: boolean): boolean {
  return canCombine && isWeightMode(weightPart(current));
}

/**
 * The mode a Free Lift exercise change loads: Spotter or Burnout carries over, as the kiosk's never-done rule (D4) does
 * (the web keeps no remembered mode, so for every exercise it loads); other modes, experimental included, go Standard.
 */
export const freeLiftMode = (profileMode: string): DynamicMode => assistPart(profileMode) ?? 'standard';

/**
 * A mode pill tapped: a weight mode as [pickWeightMode]; Spotter or Burnout turns on, or off when lit, where
 * combining is available (else the picked mode alone, as on main).
 */
export function pillModePick(current: string, currentPct: number, pill: string, canCombine: boolean): ModePick {
  return isAssistMode(pill)
    ? pickAssist(current, currentPct, pill.toLowerCase(), true, canCombine)
    : pickWeightMode(current, pill, canCombine);
}

/**
 * A coach or voice "set_mode", or "Enable Spotter": where combining is available, Spotter or Burnout turns on beside
 * the weight mode (never off) and a weight mode (Standard included) replaces the weight part and keeps the assist;
 * else the mode asked for alone, as on main.
 */
export function coachModePick(current: string, currentPct: number, mode: string, canCombine: boolean): ModePick {
  return isAssistMode(mode)
    ? pickAssist(current, currentPct, mode.toLowerCase(), false, canCombine)
    : pickWeightMode(current, mode, canCombine);
}
