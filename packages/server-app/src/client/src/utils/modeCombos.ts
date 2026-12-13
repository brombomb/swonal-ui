/**
 * Combined resistance modes: one weight mode (Standard, Eccentric, Chains, Smart Flex) plus at most one
 * assistive mode (Spotter, Burnout), carried as one mode string. The client reads and builds them only here.
 *
 * Canonical form: lower case, weight part first, joined by '+' ("chains+burnout"). Standard with an assist
 * is written as the assist alone ("spotter", "burnout"), so existing modes keep their strings. Experimental
 * firmware modes never combine. Same rules as the kiosk's ModeCombos and the server's src/server/modeCombos.ts.
 */

export const WEIGHT_MODES = ['standard', 'eccentric', 'chains', 'smart_flex'] as const;
export type WeightMode = (typeof WEIGHT_MODES)[number];

export const ASSISTS = ['spotter', 'burnout'] as const;
export type Assist = (typeof ASSISTS)[number];

/** Every combined mode, in canonical form. */
export const COMPOSITE_MODES = [
  'eccentric+spotter',
  'eccentric+burnout',
  'chains+spotter',
  'chains+burnout',
  'smart_flex+spotter',
  'smart_flex+burnout',
] as const;
export type CompositeMode = (typeof COMPOSITE_MODES)[number];

const MODE_LABELS: Record<WeightMode | Assist, string> = {
  standard: 'Standard',
  eccentric: 'Eccentric',
  chains: 'Chains',
  smart_flex: 'Smart Flex',
  spotter: 'Spotter',
  burnout: 'Burnout',
};

/** `mode` in lower case; a value that isn't a string (an older payload without one) matches no mode. */
function lower(mode: unknown): string {
  return typeof mode === 'string' ? mode.toLowerCase() : '';
}

function isAssist(value: string): value is Assist {
  return (ASSISTS as readonly string[]).includes(value);
}

function isWeightMode(value: string): value is WeightMode {
  return (WEIGHT_MODES as readonly string[]).includes(value);
}

/** Whether `mode` (any case) is one of the six combined modes. */
export function isComposite(mode: string): boolean {
  return (COMPOSITE_MODES as readonly string[]).includes(lower(mode));
}

/**
 * The weight part of `mode`: "chains" for "chains+burnout", "standard" for "spotter" and "burnout".
 * Any other string (a single weight mode, an experimental or unknown mode) comes back as it is, lower case;
 * a value that isn't a string gives "".
 */
export function weightPart(mode: string): string {
  const m = lower(mode);
  if (isAssist(m)) return 'standard';
  return isComposite(m) ? m.slice(0, m.indexOf('+')) : m;
}

/** The assistive part of `mode`: "burnout" for "chains+burnout" and "burnout"; null for any other mode. */
export function assistPart(mode: string): Assist | null {
  const m = lower(mode);
  if (isAssist(m)) return m;
  return isComposite(m) ? (m.slice(m.indexOf('+') + 1) as Assist) : null;
}

/**
 * The canonical mode for a weight mode plus an optional assist. With no assist, `weight` comes back as it is
 * (lower case; "" if it isn't a string). With one, `weight` must be standard, eccentric, chains or smart_flex and `assist` spotter or
 * burnout, else it throws (experimental modes never combine).
 */
export function compose(weight: string, assist?: string | null): string {
  const w = lower(weight);
  if (assist == null) return w;
  const a = lower(assist);
  if (!isWeightMode(w) || !isAssist(a)) throw new Error(`Cannot combine ${weight} with ${assist}`);
  return w === 'standard' ? a : `${w}+${a}`;
}

/** The name shown for `mode`: "Chains + Burnout", "Spotter", "Smart Flex"; any other string as it is, else "". */
export function label(mode: string): string {
  const m = lower(mode);
  const assist = assistPart(m);
  if (assist && isComposite(m)) return `${MODE_LABELS[weightPart(m) as WeightMode]} + ${MODE_LABELS[assist]}`;
  if (isWeightMode(m) || isAssist(m)) return MODE_LABELS[m];
  return typeof mode === 'string' ? mode : '';
}
