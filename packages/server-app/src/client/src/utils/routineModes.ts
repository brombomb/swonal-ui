import { EXPERIMENTAL_DYNAMIC_MODES } from '../types';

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
