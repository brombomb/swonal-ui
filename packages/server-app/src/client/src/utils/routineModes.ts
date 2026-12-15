import { EXPERIMENTAL_DYNAMIC_MODES } from '../types';
import { assistPart, compose, isComposite, weightPart } from './modeCombos';
import { isWeightMode } from './modePicks';

type ExperimentalModeOption = (typeof EXPERIMENTAL_DYNAMIC_MODES)[number];

/**
 * The `routineModes` of an /api/state reply: the modes that server saves in a routine. Anything but an array
 * of strings (a server that doesn't send it) reads as none, so the builder offers only the standard modes.
 */
export function parseRoutineModes(raw: unknown): string[] {
  return Array.isArray(raw) ? raw.filter((mode): mode is string => typeof mode === 'string') : [];
}

/**
 * The experimental modes the routine builder lists for a step: those the server saves in a routine
 * (`routineModes`) while experimental modes are turned on, plus the step's own mode if it is one (a routine
 * made elsewhere), so the Mode list shows what the step holds rather than falling back to its first entry.
 */
export function experimentalRoutineModeOptions(
  experimentalModesEnabled: boolean,
  routineModes: readonly string[],
  stepMode: string
): ExperimentalModeOption[] {
  return EXPERIMENTAL_DYNAMIC_MODES.filter(
    (m) => (experimentalModesEnabled && routineModes.includes(m.id)) || m.id === stepMode
  );
}

/** Whether the server saves combined modes in a routine: only then does the builder offer an Assist select. */
export function savesCombinedModes(routineModes: readonly string[]): boolean {
  return routineModes.some((mode) => isComposite(mode));
}

/** Whether a step's mode can take Spotter or Burnout: its weight part is Standard, Eccentric, Chains or Smart Flex. */
export function stepTakesAssist(stepMode: string): boolean {
  return isWeightMode(weightPart(stepMode));
}

/**
 * The Mode select's value for a step: with the Assist select ([combined]), the weight part of a step that takes an
 * assist; else (or for an experimental step) the step's own mode.
 */
export function stepWeightModeShown(stepMode: string, combined: boolean): string {
  return combined && stepTakesAssist(stepMode) ? weightPart(stepMode) : stepMode;
}

/**
 * A step's mode once the Mode select picks [picked]: with the Assist select ([combined]), a weight mode keeps the
 * step's Spotter or Burnout and an experimental one drops it; without it, the pick as it is.
 */
export function stepModeForModePick(stepMode: string, picked: string, combined: boolean): string {
  const assist = assistPart(stepMode);
  return combined && assist && isWeightMode(picked) ? compose(picked, assist) : picked;
}

/** A step's mode once the Assist select picks [assist] ("" = Off); an experimental step stays as it is. */
export function stepModeForAssistPick(stepMode: string, assist: string): string {
  return stepTakesAssist(stepMode) ? compose(weightPart(stepMode), assist || null) : stepMode;
}
