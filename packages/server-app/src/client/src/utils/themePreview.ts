/**
 * Colors, font and corners for the Companion's theme preview, from the TypeScript port of the
 * kiosk's codec (server/themes/themePackCodec.ts) so the preview uses the same Classic fallbacks
 * and accent derivation the validator checks. The preview reads a pack leniently (whatever colors
 * parse), so it can show a theme that the validator still rejects, and it never takes the locked
 * colors from a pack: the WEIGHT OFF pill and the safety colors come from constants (Classic / fixed).
 */
import { accentColors, Color, colorsFor, formatHexColor, parseHexColor, ThemePack, withAlpha } from '../../../server/themes/themePackCodec';
import {
  CLASSIC,
  COLOR_KEYS,
  ColorKey,
  CORNER_IDS,
  DEFAULT_CORNERS,
  DEFAULT_FONT_FAMILY,
  FIXED,
  FONT_FAMILY_IDS,
} from '../../../server/themes/themePackConstants';

export interface PreviewPack {
  id: string;
  name: string;
  author: string;
  version: number | null;
  dark: Map<ColorKey, Color>;
  /** null when the pack has no light variant (light mode shows Classic light). */
  light: Map<ColorKey, Color> | null;
  fontFamily: string;
  corners: string;
}

function variant(value: unknown): Map<ColorKey, Color> | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null;
  const out = new Map<ColorKey, Color>();
  for (const key of COLOR_KEYS) {
    const v = (value as Record<string, unknown>)[key];
    const c = typeof v === 'string' ? parseHexColor(v) : null;
    if (c !== null) out.set(key, c);
  }
  return out;
}

function choice(section: unknown, field: string, allowed: ReadonlySet<string>, fallback: string): string {
  if (!section || typeof section !== 'object') return fallback;
  const v = (section as Record<string, unknown>)[field];
  return typeof v === 'string' && allowed.has(v) ? v : fallback;
}

/** A pack from JSON text, leniently (bad colors are skipped), or null when the text isn't a JSON object. */
export function previewPackFromText(text: string): PreviewPack | null {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    return null;
  }
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null;
  const o = value as Record<string, unknown>;
  return {
    id: typeof o.id === 'string' ? o.id : '',
    name: typeof o.name === 'string' ? o.name.trim() : '',
    author: typeof o.author === 'string' ? o.author.trim() : '',
    version: typeof o.version === 'number' && Number.isInteger(o.version) ? o.version : null,
    dark: variant(o.dark) ?? new Map(),
    light: variant(o.light),
    fontFamily: choice(o.typography, 'family', FONT_FAMILY_IDS, DEFAULT_FONT_FAMILY),
    corners: choice(o.shape, 'corners', CORNER_IDS, DEFAULT_CORNERS),
  };
}

/** The codec's ThemePack shape, for its color functions (colorsFor, accentAdvice). */
export function asThemePack(p: PreviewPack): ThemePack {
  return {
    id: p.id || 'preview',
    name: p.name || 'Preview',
    version: p.version ?? 1,
    author: p.author,
    dark: p.dark,
    light: p.light,
    fontFamily: p.fontFamily,
    corners: p.corners,
  };
}

/** A color as CSS rgba(), alpha included (the browser composites it like the kiosk does). */
export function cssColor(c: Color): string {
  const a = ((c >>> 24) & 0xff) / 255;
  return `rgba(${(c >>> 16) & 0xff}, ${(c >>> 8) & 0xff}, ${c & 0xff}, ${Number(a.toFixed(3))})`;
}

const hex = (text: string): Color => parseHexColor(text)!;

/**
 * The warning banner's border (SwonalThemeTokens' warningBorder), which isn't in constants.json;
 * tests/themesPanel.test.ts checks these against the Kotlin source.
 */
export const WARNING_BORDER = { dark: 0x66f59e0b, light: 0x73d97706 } as const;

export interface PreviewColors {
  /** Every key the pack can set: the pack's, else Classic's. */
  keys: Record<ColorKey, string>;
  accent: string;
  accentMuted: string;
  accentGlow: string;
  accentInk: string;
  accentText: string;
  /** Drawn faded from textMuted, as the dial does. */
  tickMajor: string;
  idleArc: string;
  unitLabel: string;
  /** Locked: the WEIGHT OFF pill always uses Classic's colors for the mode. */
  weightOffBg: string;
  weightOffBorder: string;
  weightOffText: string;
  /** Locked: the fixed safety colors. */
  warningBg: string;
  warningBorder: string;
  warningText: string;
}

export function previewColors(pack: PreviewPack, isDark: boolean, accentHex: string): PreviewColors {
  const colors = colorsFor(asThemePack(pack), isDark);
  const keys = {} as Record<ColorKey, string>;
  for (const k of COLOR_KEYS) keys[k] = cssColor(colors.get(k)!);
  const a = accentColors(isDark, accentHex);
  const fixed = isDark ? FIXED.dark : FIXED.light;
  const classic = isDark ? CLASSIC.dark : CLASSIC.light;
  const textPrimary = colors.get('textPrimary')!;
  const textMuted = colors.get('textMuted')!;
  return {
    keys,
    accent: cssColor(a.accentPrimary),
    accentMuted: cssColor(a.accentMuted),
    accentGlow: cssColor(withAlpha(a.accentPrimary, 0.35)),
    accentInk: cssColor(a.accentInk),
    accentText: cssColor(a.accentText),
    tickMajor: cssColor(withAlpha(textMuted, 0.34)),
    idleArc: cssColor(withAlpha(textMuted, 0.38)),
    unitLabel: cssColor(withAlpha(textPrimary, 0.8)),
    weightOffBg: cssColor(hex(fixed.dialPillIdleBg)),
    weightOffBorder: cssColor(hex(classic.borderTopHighlight)),
    weightOffText: cssColor(hex(fixed.dialPillIdleText)),
    warningBg: cssColor(hex(fixed.warningBg)),
    warningBorder: cssColor(isDark ? WARNING_BORDER.dark : WARNING_BORDER.light),
    warningText: cssColor(hex(fixed.warningText)),
  };
}

/** A few of the pack's colors for a small swatch strip (dark variant). */
export function swatchStrip(pack: PreviewPack): string[] {
  const colors = colorsFor(asThemePack(pack), true);
  return (['canvas', 'surfaceTop', 'elevated', 'textMuted', 'textPrimary'] as ColorKey[]).map((k) =>
    formatHexColor(colors.get(k)!)
  );
}

/**
 * ThemeCorners.radiusDp on the kiosk (ThemeFontFamily.kt): sharp keeps 35% with a 2 dp floor,
 * standard is unchanged, round is 1.5x up to 28 dp (radii already 28 or more are left alone).
 * tests/themesPanel.test.ts checks these numbers against the Kotlin source.
 */
export const CORNER_RULES = { sharpFactor: 0.35, sharpMinDp: 2, roundFactor: 1.5, roundMaxDp: 28 } as const;

export function cornerRadius(baseDp: number, corners: string): number {
  if (corners === 'sharp') return Math.max(baseDp * CORNER_RULES.sharpFactor, Math.min(baseDp, CORNER_RULES.sharpMinDp));
  if (corners === 'round') return baseDp >= CORNER_RULES.roundMaxDp ? baseDp : Math.min(baseDp * CORNER_RULES.roundFactor, CORNER_RULES.roundMaxDp);
  return baseDp;
}

/** The CSS font stack the preview uses for a pack's font (subsets in public/fonts/theme-preview). */
export function previewFontStack(family: string): string {
  if (family === 'atkinson-hyperlegible-next') return "'Swonal Preview Atkinson Hyperlegible Next', 'Atkinson Hyperlegible Next', system-ui, sans-serif";
  if (family === 'barlow') return "'Swonal Preview Barlow', 'Barlow', system-ui, sans-serif";
  return "'Inter', system-ui, -apple-system, 'Segoe UI', Roboto, sans-serif";
}
