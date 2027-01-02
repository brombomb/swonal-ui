import { modeSupportsModifier } from '../types';
import { assistPart, weightPart } from './modeCombos';
import { liveModeLabel } from './modePicks';

export type ModeIconKey =
  | 'standard'
  | 'eccentric'
  | 'chains'
  | 'smart_flex'
  | 'spotter'
  | 'burnout'
  | 'experimental';

export type ModeFanoutEvent = 'toggle' | 'select_mode' | 'outside_click' | 'weight_engaged' | 'dismiss';

export interface CollapsedModePresentation {
  icons: ModeIconKey[];
  modifierBadge: string | null;
  label: string;
  ariaLabel: string;
}

export function iconKeyForPart(part: string): ModeIconKey {
  switch (part.toLowerCase()) {
    case 'standard':
      return 'standard';
    case 'eccentric':
      return 'eccentric';
    case 'chains':
      return 'chains';
    case 'smart_flex':
      return 'smart_flex';
    case 'spotter':
      return 'spotter';
    case 'burnout':
      return 'burnout';
    default:
      return 'experimental';
  }
}

/**
 * Resolves the collapsed monotone icon pill presentation for `activeMode` and `modifierPct`.
 * Mirrors `ModeIconSpec.resolveCollapsed` on Android Kiosk:
 * - Single weight mode (`standard`, `eccentric`, `chains`, `smart_flex`): `[weightIcon]`
 * - Standard + assist (`spotter`, `burnout`): `[assistIcon]`
 * - Combined weight + assist (`chains+burnout`, `eccentric+spotter`, etc.): `[weightIcon, assistIcon]`
 * - Experimental or unknown mode: `['experimental']`
 */
export function resolveCollapsedModeIcons(
  activeMode: string,
  modifierPct: number
): CollapsedModePresentation {
  const norm = (typeof activeMode === 'string' ? activeMode.trim().toLowerCase() : '') || 'standard';
  const weight = weightPart(norm);
  const assist = assistPart(norm);

  const icons: ModeIconKey[] =
    assist && weight === 'standard'
      ? [iconKeyForPart(assist)]
      : assist
        ? [iconKeyForPart(weight), iconKeyForPart(assist)]
        : [iconKeyForPart(weight)];

  const modifierBadge =
    modeSupportsModifier(norm) && modifierPct > 0
      ? `${norm === 'eccentric_reduction' ? '-' : '+'}${modifierPct}%`
      : null;

  const label = liveModeLabel(norm) || 'Standard';
  const badgePart = modifierBadge ? ` (${modifierBadge})` : '';
  const ariaLabel = `Lift mode: ${label}${badgePart}. Tap to change`;

  return { icons, modifierBadge, label, ariaLabel };
}

/**
 * Hardware-safe collapsed/expanded transition rule for the lift mode fan-out.
 * Whenever `weightEngaged` is true, the fan-out MUST remain collapsed (`false`) so `WEIGHT OFF`
 * is never obstructed.
 */
export function reduceModeFanoutState(
  currentlyExpanded: boolean,
  event: ModeFanoutEvent,
  weightEngaged: boolean
): boolean {
  if (weightEngaged) return false;
  switch (event) {
    case 'toggle':
      return !currentlyExpanded;
    case 'select_mode':
    case 'outside_click':
    case 'weight_engaged':
    case 'dismiss':
      return false;
  }
}
