/**
 * Theme pack files: a TypeScript port of the kiosk's `ThemePackCodec.kt`, `ThemeContrast.kt`
 * (`ThemeContrast` and `ThemePackValidator`) and the parts of `SwonalThemeTokens` / `ColorMath` /
 * `DialLook` they use. The home server validates every pack with this before storing it, and the
 * kiosk validates it again with the Kotlin original before using it, so the two must agree exactly:
 * the same accept / reject, the same reason text and the same warnings. The shared fixtures in
 * `packages/theme-packs/fixtures/` run through both (`tests/themePackParity.test.ts` here,
 * `ThemePackParityTest.kt` on the kiosk).
 *
 * Porting notes (each matches the Kotlin, not JavaScript's defaults):
 * - Kotlin Floats (the dial alphas, accent alphas) go through Math.fround, and Float.roundToInt is
 *   Math.round on the float.
 * - `String.trim()` in Kotlin trims a different set of characters than JavaScript's (U+001C..U+001F
 *   yes, U+FEFF no): kotlinTrim below.
 * - UTF-8 byte counts follow Java's encoder, which writes a lone surrogate as one byte ('?').
 * - Ratios print like Java's `%.2f` (half up on the shortest decimal form).
 * - Objects are Maps and id lists are Sets: `__proto__` or `constructor` is just text.
 */
import { hasLoneSurrogate, hasLoneSurrogateText, JsonValue, parseStrictJson, quoteJsonString, plainInt } from './strictJson';
import {
  ACCENT_SWATCHES,
  BUILT_IN_ID_SET,
  CLASSIC,
  COLOR_KEY_SET,
  COLOR_KEYS,
  ColorKey,
  CONTRAST,
  CORNER_IDS,
  DEFAULT_CORNERS,
  DEFAULT_FONT_FAMILY,
  DIAL,
  FIXED,
  FONT_FAMILY_IDS,
  FORMAT,
  LONE_SURROGATE,
  MAX_AUTHOR_LENGTH,
  MAX_BYTES,
  MAX_NAME_LENGTH,
  SCHEMA_VERSION,
  UNKNOWN_CORNERS_WARNING,
  UNKNOWN_FONT_WARNING,
} from './themePackConstants';

/** A color as 0xAARRGGBB (unsigned). */
export type Color = number;
export type Variant = Map<ColorKey, Color>;

export interface ThemePack {
  id: string;
  name: string;
  version: number;
  author: string;
  /** The colors the dark variant sets; every other one is Classic's. */
  dark: Variant;
  /** The light variant's colors, or null when the pack has none (Classic light is used). */
  light: Variant | null;
  /** A font family id this app has (an unknown one in the file falls back to the default with a warning). */
  fontFamily: string;
  corners: string;
  /**
   * A `typography.family` / `shape.corners` value from the file this app doesn't know (a pack from a
   * newer app): fontFamily / corners fell back to the default, and serialize writes the value back
   * while they still are the default, so the pack round-trips unchanged.
   */
  unknownFontFamilyId?: string | null;
  unknownCornersId?: string | null;
}

export type ThemePackParseResult =
  | { ok: true; pack: ThemePack; warnings: string[] }
  | { ok: false; reason: string; failures: string[] };

/** Every reason for a rejection, one per line: the failed contrast checks, else the reason. */
export function rejectionReasons(result: { reason: string; failures: string[] }): string[] {
  return result.failures.length > 0 ? result.failures : [result.reason];
}

const ID_PATTERN = /^[a-z0-9][a-z0-9-]{0,39}$/;
const HEX_PATTERN = /^#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$/;

// --- Kotlin and Java behaviour ---------------------------------------------------------------

/** Kotlin's Char.isWhitespace (Character.isWhitespace or isSpaceChar), for kotlinTrim. */
const KOTLIN_WS = /[\t\n\u000B\f\r\u001C-\u001F \u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]/;

/** Kotlin's String.trim(). */
export function kotlinTrim(s: string): string {
  let start = 0;
  let end = s.length;
  while (start < end && KOTLIN_WS.test(s[start])) start++;
  while (end > start && KOTLIN_WS.test(s[end - 1])) end--;
  return s.slice(start, end);
}

/** The bytes Java's UTF-8 encoder writes for [s] (a lone surrogate becomes one '?' byte). */
export function javaUtf8Length(s: string): number {
  let n = 0;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c < 0x80) n += 1;
    else if (c < 0x800) n += 2;
    else if (c >= 0xd800 && c <= 0xdbff) {
      const next = s.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        n += 4;
        i++;
      } else n += 1;
    } else if (c >= 0xdc00 && c <= 0xdfff) n += 1;
    else n += 3;
  }
  return n;
}

/** Java's `String.format("%.2f", v)` for a finite, non-negative v below 1e21: half up on the shortest decimal form. */
export function javaFixed2(v: number): string {
  // Below 1e-6 String(v) is exponential ("1e-7"); everything below 0.005 prints as 0.00 anyway.
  if (v < 0.005) return '0.00';
  const text = String(v);
  const [intPart, frac = ''] = text.split('.');
  const digits = (intPart + (frac + '000').slice(0, 2)).split('').map(Number);
  if ((frac[2] ?? '0') >= '5') {
    let k = digits.length - 1;
    for (;;) {
      if (k < 0) {
        digits.unshift(1);
        break;
      }
      if (digits[k] === 9) {
        digits[k] = 0;
        k--;
      } else {
        digits[k]++;
        break;
      }
    }
  }
  const all = digits.join('');
  return all.slice(0, all.length - 2) + '.' + all.slice(all.length - 2);
}

/**
 * Control characters (as Java's Character.isISOControl), the line and paragraph separators, and the
 * invisible format characters: zero-width space, byte-order mark, soft hyphen, word joiners, the bidi
 * marks, embeddings, overrides and isolates, and the other format characters of the Basic Multilingual
 * Plane. The kiosk's explicit list, per UTF-16 code unit. ZWNJ and ZWJ (U+200C, U+200D) are allowed.
 */
function hasHiddenCharacters(text: string): boolean {
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    if (
      c <= 0x1f ||
      (c >= 0x7f && c <= 0x9f) ||
      c === 0x00ad ||
      (c >= 0x0600 && c <= 0x0605) ||
      c === 0x061c ||
      c === 0x06dd ||
      c === 0x070f ||
      (c >= 0x0890 && c <= 0x0891) ||
      c === 0x08e2 ||
      c === 0x180e ||
      c === 0x200b ||
      (c >= 0x200e && c <= 0x200f) ||
      (c >= 0x2028 && c <= 0x202e) ||
      (c >= 0x2060 && c <= 0x2064) ||
      (c >= 0x2066 && c <= 0x206f) ||
      c === 0xfeff ||
      (c >= 0xfff9 && c <= 0xfffb)
    ) {
      return true;
    }
  }
  return false;
}

/**
 * At least one character that draws something: not whitespace (as Kotlin's), not a joiner and not a
 * variation selector (U+FE00 to U+FE0F, U+E0100 to U+E01EF), which only picks how the character
 * before it looks. Walks code points, as the kiosk does.
 */
function hasVisibleCharacter(text: string): boolean {
  for (const ch of text) {
    const c = ch.codePointAt(0)!;
    const invisible =
      KOTLIN_WS.test(ch) || c === 0x200c || c === 0x200d || (c >= 0xfe00 && c <= 0xfe0f) || (c >= 0xe0100 && c <= 0xe01ef);
    if (!invisible) return true;
  }
  return false;
}

// --- Colors ----------------------------------------------------------------------------------

/** [text] as a color if it is exactly `#RRGGBB` (opaque) or `#AARRGGBB`, else null. */
export function parseHexColor(text: string): Color | null {
  if (!HEX_PATTERN.test(text)) return null;
  const digits = text.slice(1);
  const value = parseInt(digits, 16);
  return digits.length === 6 ? (0xff000000 | value) >>> 0 : value >>> 0;
}

/** `#RRGGBB` for an opaque color, else `#AARRGGBB` (upper case). */
export function formatHexColor(color: Color): string {
  const c = color >>> 0;
  if (c >>> 24 === 0xff) return '#' + (c & 0xffffff).toString(16).toUpperCase().padStart(6, '0');
  return '#' + c.toString(16).toUpperCase().padStart(8, '0');
}

const hex = (text: string): Color => parseHexColor(text)!;

function alphaOf(c: Color): number {
  return (c >>> 24) & 0xff;
}

/** ColorMath.withAlpha: [alphaFraction] is a Kotlin Float. */
export function withAlpha(color: Color, alphaFraction: number): Color {
  const f = Math.fround(Math.min(1, Math.max(0, Math.fround(alphaFraction))));
  const a = Math.round(Math.fround(f * 255));
  return ((a << 24) | (color & 0xffffff)) >>> 0;
}

/** WCAG relative luminance (0 black to 1 white) of the RGB; alpha is ignored. */
export function relativeLuminance(color: Color): number {
  const lin = (channel: number) => {
    const s = channel / 255.0;
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
  };
  return 0.2126 * lin((color >>> 16) & 0xff) + 0.7152 * lin((color >>> 8) & 0xff) + 0.0722 * lin(color & 0xff);
}

/** Contrast ratio (1 to 21) of two colors' RGB; composite translucent ones first. */
export function contrastRatio(a: Color, b: Color): number {
  const la = relativeLuminance(a);
  const lb = relativeLuminance(b);
  return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
}

/** [top] drawn at its own alpha over [under] (taken as opaque): the opaque color on screen. */
export function composite(top: Color, under: Color): Color {
  const a = alphaOf(top) / 255.0;
  const ch = (shift: number) => {
    const t = (top >>> shift) & 0xff;
    const u = (under >>> shift) & 0xff;
    return Math.min(255, Math.max(0, Math.round(t * a + u * (1 - a))));
  };
  return ((0xff << 24) | (ch(16) << 16) | (ch(8) << 8) | ch(0)) >>> 0;
}

/** Contrast of [text] (composited over [background], as drawn) against the opaque [background]. */
export function textRatio(text: Color, background: Color): number {
  return contrastRatio(composite(text, background), background);
}

/**
 * The color [t] (0 to 1) of the way from [from] to [to] as Android 6 draws most gradients: each
 * channel and the alpha interpolated on their own (unpremultiplied). ThemeContrast.mixUnpremultiplied.
 */
export function mixUnpremultiplied(from: Color, to: Color, t: number): Color {
  const ch = (shift: number) => {
    const f = (from >>> shift) & 0xff;
    const g = (to >>> shift) & 0xff;
    return Math.min(255, Math.max(0, Math.round(f + (g - f) * t)));
  };
  return ((ch(24) << 24) | (ch(16) << 16) | (ch(8) << 8) | ch(0)) >>> 0;
}

/**
 * The color [t] (0 to 1) of the way from [from] to [to] as HWUI draws a two-color gradient with stops
 * at 0 and 1: the premultiplied colors mixed, returned unpremultiplied. ThemeContrast.mixPremultiplied.
 */
export function mixPremultiplied(from: Color, to: Color, t: number): Color {
  const fa = alphaOf(from) / 255.0;
  const ta = alphaOf(to) / 255.0;
  const a = fa + (ta - fa) * t;
  const ch = (shift: number) => {
    if (a <= 0.0) return 0;
    const f = fa * ((from >>> shift) & 0xff);
    const g = ta * ((to >>> shift) & 0xff);
    return Math.min(255, Math.max(0, Math.round((f + (g - f) * t) / a)));
  };
  const alpha = Math.min(255, Math.max(0, Math.round(a * 255)));
  return ((alpha << 24) | (ch(16) << 16) | (ch(8) << 8) | ch(0)) >>> 0;
}

/** The points strictly between two gradient stops the check measures at: k / gradientSteps. */
export const BETWEEN_STOPS: readonly number[] = Array.from(
  { length: CONTRAST.gradientSteps - 1 },
  (_, i) => (i + 1) / CONTRAST.gradientSteps
);
/** BETWEEN_STOPS and the two stops: a whole gradient segment. */
const WHOLE_SEGMENT: readonly number[] = [0.0, ...BETWEEN_STOPS, 1.0];

/** ColorMath.getContrastTextColor: near-black on a light accent, white on a dark one. */
function contrastTextColor(bg: Color): Color {
  const lin = (s: number) => (s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4));
  const r = ((bg >>> 16) & 0xff) / 255.0;
  const g = ((bg >>> 8) & 0xff) / 255.0;
  const b = (bg & 0xff) / 255.0;
  const lum = 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
  return lum > 0.42 ? 0xff07090e : 0xffffffff;
}

/** ColorMath.mixAccentInkLight: color-mix(in srgb, accent 52%, #0f172a). */
function mixAccentInkLight(accent: Color): Color {
  const ch = (v: number, base: number) => Math.min(255, Math.max(0, Math.round(0.52 * v + 0.48 * base)));
  const r = ch((accent >>> 16) & 0xff, 15);
  const g = ch((accent >>> 8) & 0xff, 23);
  const b = ch(accent & 0xff, 42);
  return ((0xff << 24) | (r << 16) | (g << 8) | b) >>> 0;
}

// --- Palette ---------------------------------------------------------------------------------

const CLASSIC_COLORS = {
  dark: new Map(COLOR_KEYS.map((k) => [k, hex(CLASSIC.dark[k])])) as Variant,
  light: new Map(COLOR_KEYS.map((k) => [k, hex(CLASSIC.light[k])])) as Variant,
};

/** Every color key for the pack's dark ([isDark]) or light variant: the pack's, else Classic's. */
export function colorsFor(pack: ThemePack, isDark: boolean): Variant {
  const base = isDark ? CLASSIC_COLORS.dark : CLASSIC_COLORS.light;
  const own = isDark ? pack.dark : pack.light;
  const merged = new Map(base);
  if (own) for (const [k, v] of own) merged.set(k, v);
  return merged;
}

/** The accent colors the kiosk's palette derives from [accentHex] (SwonalThemeTokens.resolveVariant). */
export function accentColors(isDark: boolean, accentHex: string) {
  const accent = parseHexColor(accentHex) ?? 0xff00f0ff;
  return {
    accentPrimary: accent,
    accentGlow: withAlpha(accent, 0.35),
    accentMuted: withAlpha(accent, 0.15),
    accentInk: isDark ? accent : mixAccentInkLight(accent),
    accentText: contrastTextColor(accent),
  };
}

interface Palette {
  isDark: boolean;
  accentPrimary: Color;
  accentGlow: Color;
  accentMuted: Color;
  accentInk: Color;
  accentText: Color;
  c: Variant;
  warningBg: Color;
  warningText: Color;
  criticalBg: Color;
  criticalText: Color;
  successBg: Color;
  successText: Color;
  dialPillIdleBg: Color;
  dialPillIdleText: Color;
  goldInk: Color;
}

function resolveVariant(isDark: boolean, accentHex: string, pack: ThemePack | null): Palette {
  const fixed = isDark ? FIXED.dark : FIXED.light;
  return {
    isDark,
    ...accentColors(isDark, accentHex),
    c: pack ? colorsFor(pack, isDark) : isDark ? CLASSIC_COLORS.dark : CLASSIC_COLORS.light,
    warningBg: hex(fixed.warningBg),
    warningText: hex(fixed.warningText),
    criticalBg: hex(fixed.criticalBg),
    criticalText: hex(fixed.criticalText),
    successBg: hex(fixed.successBg),
    successText: hex(fixed.successText),
    dialPillIdleBg: hex(fixed.dialPillIdleBg),
    dialPillIdleText: hex(fixed.dialPillIdleText),
    goldInk: hex(fixed.awardGoldInk),
  };
}

// --- The contrast check (ThemePackValidator) -------------------------------------------------

const PILL_PULSE_MIN_ALPHA = Math.fround(DIAL.pillPulseMinAlpha);
/** The WEIGHT ON pill's fill alphas the check measures: k/8 of the way from its low point to opaque (Kotlin Floats). */
export const PULSE_ALPHAS: readonly number[] = WHOLE_SEGMENT.map((t) =>
  Math.fround(PILL_PULSE_MIN_ALPHA + Math.fround(Math.fround(1 - PILL_PULSE_MIN_ALPHA) * Math.fround(t)))
);

/**
 * One background (or disk position) by [name]: the [colors] its check measures, the lowest ratio
 * counting, and the [span] of the gradient they lie in. Vs Classic, a point between two gradient
 * stops is held to Classic's lowest ratio over its whole span, ends included. ThemePackValidator.Bg.
 */
interface Bg {
  name: string;
  colors: Color[];
  span: Color[];
}

const bgOf = (name: string, colors: Color[], span: Color[] = colors): Bg => ({ name, colors, span });

/** The cards, pills, bar and dialogs drawn over [under] (part of the backdrop), named with [where]. */
class Over {
  readonly cards: Bg[];
  readonly cardsSolidFirst: Bg[];
  readonly all: Bg[];
  constructor(p: Palette, under: Bg, where: string) {
    const c = (k: ColorKey) => p.c.get(k)!;
    const on = (color: Color, base: Bg, name: string) =>
      bgOf(
        name,
        base.colors.map((b) => composite(color, b)),
        base.span.map((b) => composite(color, b))
      );
    const card = (ts: readonly number[], unders: Color[]) =>
      unders.flatMap((u) => ts.map((t) => composite(mixPremultiplied(c('surfaceTop'), c('surfaceBottom'), t), u)));
    const top = on(c('surfaceTop'), under, `surface top${where}`);
    const bottom = on(c('surfaceBottom'), under, `surface bottom${where}`);
    const solid = on(c('surfaceSolid'), under, `surface solid${where}`);
    const cardBetween = bgOf(
      `surface between top and bottom${where}`,
      card(BETWEEN_STOPS, under.colors),
      card(WHOLE_SEGMENT, under.span)
    );
    this.cards = [top, bottom, solid, cardBetween];
    this.cardsSolidFirst = [solid, top, bottom, cardBetween];
    this.all = [
      top,
      bottom,
      solid,
      on(c('elevated'), under, `elevated${where}`),
      on(c('elevated'), solid, `elevated on a card${where}`),
      on(c('elevated'), top, `elevated on a card top${where}`),
      on(c('elevated'), bottom, `elevated on a card bottom${where}`),
      on(c('secondaryBar'), under, `secondary bar${where}`),
      on(c('dialog'), under, `dialog${where}`),
      cardBetween,
      on(c('elevated'), cardBetween, `elevated on a card between top and bottom${where}`),
    ];
  }
}

/**
 * The palette's backgrounds as drawn, composited onto the (opaque) canvas: the backdrop (a radial
 * gradient from the center glow to the canvas, unpremultiplied) and the card gradient (surface top to
 * surface bottom, premultiplied) measured at their ends and between them. The backdrop also has the
 * pack's grid drawn over all of it, so text drawn directly on the backdrop is also measured on a grid
 * line. Everything see-through over the backdrop (cards, pills, the secondary bar, dialogs and the
 * dial) is measured over its gradient alone: the grid is a faint 1 px line, and counting it under them
 * would fail reasonable see-through cards. ThemePackValidator.Backgrounds.
 */
class Backgrounds {
  canvas: Color;
  canvasCenter: Color;
  /**
   * The backdrop's gradient, from the center glow to the canvas: what the dial and dialogs are
   * measured over (not the grid).
   */
  backdrop: Color[];
  private parts: Bg[];
  private gridParts: Bg[];
  private overCanvas: Over;
  private overCenter: Over;
  private overBetween: Over;
  constructor(p: Palette) {
    const c = (k: ColorKey) => p.c.get(k)!;
    this.canvas = c('canvas');
    this.canvasCenter = composite(c('canvasCenter'), this.canvas);
    const gridOver = (colors: Color[]) => colors.map((col) => composite(c('gridLine'), col));
    const canvasBetween = BETWEEN_STOPS.map((t) => composite(mixUnpremultiplied(c('canvasCenter'), this.canvas, t), this.canvas));
    this.backdrop = [this.canvasCenter, ...canvasBetween, this.canvas];
    this.parts = [
      bgOf('canvas', [this.canvas]),
      bgOf('canvas center', [this.canvasCenter]),
      bgOf('canvas between center and edge', canvasBetween, this.backdrop),
    ];
    // Text drawn directly on a grid line on the backdrop (only there).
    this.gridParts = [
      bgOf('grid line on canvas', gridOver([this.canvas])),
      bgOf('grid line on canvas center', gridOver([this.canvasCenter])),
      bgOf('grid line on canvas between center and edge', gridOver(canvasBetween), gridOver(this.backdrop)),
    ];
    this.overCanvas = new Over(p, this.parts[0], '');
    this.overCenter = new Over(p, this.parts[1], ' over the canvas center');
    this.overBetween = new Over(p, this.parts[2], ' over the canvas between center and edge');
  }

  /** The backdrop's gradient by name, without the grid: the canvas, the center glow, and between them. */
  backdropParts(): Bg[] {
    return this.parts;
  }

  /** The card backgrounds (a selected chip sits on one), by name, over all of the backdrop. */
  cards(): Bg[] {
    return [...this.overCanvas.cardsSolidFirst, ...this.overCenter.cards, ...this.overBetween.cards];
  }

  /** Every background text can sit on, by name. */
  all(): Bg[] {
    return [
      this.parts[0],
      this.gridParts[0],
      this.parts[1],
      this.gridParts[1],
      ...this.overCanvas.all,
      ...this.overCenter.all,
      this.parts[2],
      this.gridParts[2],
      ...this.overBetween.all,
    ];
  }
}

function pillFill(p: Palette, engaged: boolean, statusUnknown: boolean, pulseAlpha: number): Color {
  if (engaged) return withAlpha(p.accentPrimary, pulseAlpha);
  if (statusUnknown) return p.warningBg;
  return p.dialPillIdleBg;
}

function pillText(p: Palette, engaged: boolean, statusUnknown: boolean): Color {
  if (engaged) return p.accentText;
  if (statusUnknown) return p.warningText;
  return p.dialPillIdleText;
}

/**
 * The idle dial's text and pills at each idle disk stop and between them (the disk is one gradient,
 * mixed unpremultiplied), each by its lowest ratio over what LoadDialView draws beneath the disk: the
 * backdrop (anywhere between the canvas and the center glow; not the grid) alone and with each of
 * [spotlights] (accentGlow colors) as the idle spotlight, and as the engaged spotlight and disk glow at
 * full strength, where their fade starts when weight goes off. A translucent disk shows them through.
 * All need CONTRAST.minText.
 */
function idleDiskChecks(p: Palette, spotlights: Color[], bg: Backgrounds = new Backgrounds(p)): Array<[string, number]> {
  const textPrimary = p.c.get('textPrimary')!;
  const unitLabel = withAlpha(textPrimary, DIAL.unitLabelAlpha);
  const weightOffFill = pillFill(p, false, false, 1);
  const weightOffText = pillText(p, false, false);
  const unknownFill = pillFill(p, false, true, 1);
  const unknownText = pillText(p, false, true);
  const center = p.c.get('dialIdleCenter')!;
  const mid = p.c.get('dialIdleMid')!;
  const edge = p.c.get('dialIdleEdge')!;
  const between = (from: Color, to: Color) => BETWEEN_STOPS.map((t) => mixUnpremultiplied(from, to, t));
  const disk: Array<[string, Color[]]> = [
    ['center', [center]],
    ['between center and mid', between(center, mid)],
    ['mid', [mid]],
    ['between mid and edge', between(mid, edge)],
    ['edge', [edge]],
  ];
  // Settled, the idle spotlight; as weight goes off, the idle disk is drawn at once while the engaged
  // spotlight and disk glow fade out from full strength beneath it.
  const underIdleDisk = bg.backdrop.flatMap((backdrop) => [
    backdrop,
    ...spotlights.flatMap((glow) => [composite(withPaintAlpha(glow, SPOTLIGHT_IDLE_PAINT_ALPHA), backdrop), engagedUnderDisk(glow, backdrop)]),
  ]);
  return disk.flatMap(([name, colors]): Array<[string, number]> => {
    const lowest = (measure: (disk: Color) => number) =>
      Math.min(...colors.flatMap((color) => underIdleDisk.map((under) => measure(composite(color, under)))));
    return [
      [`dial weight on the idle disk ${name}`, lowest((disk) => textRatio(textPrimary, disk))],
      [`dial unit label on the idle disk ${name}`, lowest((disk) => textRatio(unitLabel, disk))],
      [`WEIGHT OFF pill label on the idle disk ${name}`, lowest((disk) => textRatio(weightOffText, composite(weightOffFill, disk)))],
      [`motor status pill on the idle disk ${name}`, lowest((disk) => textRatio(unknownText, composite(unknownFill, disk)))],
    ];
  });
}

/**
 * The checks that don't name an accent. [spotlights] is each swatch's accentGlow: the idle disk is
 * measured over each one's idle spotlight, and the lowest ratio counts.
 */
function surfaceFailures(variant: string, p: Palette, classic: Palette, spotlights: Color[]): string[] {
  const out: string[] = [];
  const need = (what: string, ratio: number, min: number) => {
    if (ratio < min) out.push(`${variant}: ${what} is ${javaFixed2(ratio)}:1, needs ${javaFixed2(min)}:1`);
  };
  const bg = new Backgrounds(p);
  const textPrimary = p.c.get('textPrimary')!;
  const textMuted = p.c.get('textMuted')!;
  const lowest = (colors: Color[], measure: (bg: Color) => number) => Math.min(...colors.map(measure));
  for (const b of bg.all()) {
    need(`textPrimary on ${b.name}`, lowest(b.colors, (col) => textRatio(textPrimary, col)), CONTRAST.minText);
    need(`textMuted on ${b.name}`, lowest(b.colors, (col) => textRatio(textMuted, col)), CONTRAST.minText);
  }

  for (const [what, ratio] of idleDiskChecks(p, spotlights, bg)) need(what, ratio, CONTRAST.minText);
  // The tick ring sits outside the spotlight's colored part, on the backdrop: both ends of it and
  // the gradient between them (a grid crosshair or line crossing a tick isn't counted).
  const tickRing = (q: Palette, backdrop: Color[]) =>
    lowest(backdrop, (col) => textRatio(withAlpha(q.c.get('textMuted')!, DIAL.idleMajorTickAlpha), col));
  const classicParts = new Backgrounds(classic).backdropParts();
  bg.backdropParts().forEach((mine, i) => {
    need(`idle tick ring on ${mine.name}`, tickRing(p, mine.colors), tickRing(classic, classicParts[i].span) * CONTRAST.classicShare);
  });

  for (const b of bg.all()) {
    const onTint = (text: Color, tint: Color) => lowest(b.colors, (col) => textRatio(text, composite(tint, col)));
    need(`warning text on ${b.name}`, onTint(p.warningText, p.warningBg), CONTRAST.minText);
    need(`critical text on ${b.name}`, onTint(p.criticalText, p.criticalBg), CONTRAST.minText);
    need(`success text on ${b.name}`, onTint(p.successText, p.successBg), CONTRAST.minText);
  }
  // A dialog sits over the backdrop wherever it opens: over all of its gradient.
  need(
    'award gold on a dialog',
    lowest(bg.backdrop, (b) => textRatio(p.goldInk, composite(p.c.get('dialog')!, b))),
    CONTRAST.minLarge
  );
  return out;
}

function accentFailuresFor(label: string, p: Palette, classic: Palette): string[] {
  const out: string[] = [];
  const need = (what: string, ratio: number, min: number) => {
    if (ratio < min) out.push(`${label}: ${what} is ${javaFixed2(ratio)}:1, needs ${javaFixed2(min)}:1`);
  };
  const needVsClassic = (what: string, ratio: number, classicRatio: number, target: number) =>
    need(what, ratio, Math.min(target, classicRatio * CONTRAST.classicShare));

  const bg = new Backgrounds(p);
  const classicBg = new Backgrounds(classic);
  const lowest = (colors: Color[], measure: (bg: Color) => number) => Math.min(...colors.map(measure));
  // The engaged disk: the accent tint at its center blending into surface solid at its edge (a
  // two-stop gradient HWUI mixes premultiplied), at its stops and between them.
  const engagedDisk = (q: Palette): Bg[] => {
    const center = q.accentMuted;
    const edge = q.c.get('surfaceSolid')!;
    const at = (ts: readonly number[]) => ts.map((t) => mixPremultiplied(center, edge, t));
    return [bgOf('center', [center]), bgOf('between center and edge', at(BETWEEN_STOPS), at(WHOLE_SEGMENT)), bgOf('edge', [edge])];
  };
  const disk = engagedDisk(p);
  const classicDisk = engagedDisk(classic);

  // The weight number on the bare engaged disk (before the glow comes up), anywhere on it, over the
  // backdrop's gradient (its ends and between): 4.5:1 whatever Classic does.
  need(
    'dial weight on the engaged disk',
    Math.min(
      ...disk.flatMap((d) => d.colors).flatMap((color) => bg.backdrop.map((b) => textRatio(p.c.get('textPrimary')!, composite(color, b))))
    ),
    CONTRAST.minText
  );

  // What sits on the engaged disk, measured at the disk's center and edge stops and between them (a
  // two-stop gradient HWUI mixes premultiplied) over what LoadDialView draws beneath the disk: the
  // backdrop alone (as engagement starts) and with the accent spotlight and disk glow at full
  // engagement. The backdrop under the dial lies anywhere between the canvas and the center glow, so
  // its whole gradient counts. The lowest ratio is the one checked.
  const engagedUnders = (q: Palette, qBg: Backgrounds) =>
    qBg.backdrop.flatMap((backdrop) => [backdrop, engagedUnderDisk(q.accentGlow, backdrop)]);
  const unders = engagedUnders(p, bg);
  const classicUnders = engagedUnders(classic, classicBg);
  const onEngagedDisk = (diskColors: Color[], under: Color[], measure: (d: Color) => number) =>
    Math.min(...diskColors.flatMap((color) => under.map((u) => measure(composite(color, u)))));
  const weightOnDisk = (q: Palette, diskColors: Color[], under: Color[]) =>
    onEngagedDisk(diskColors, under, (d) => textRatio(q.c.get('textPrimary')!, d));
  const weightOnPillAt = (pulseAlpha: number, q: Palette, diskColors: Color[], under: Color[]) =>
    onEngagedDisk(diskColors, under, (d) => {
      const fill = pillFill(q, true, false, pulseAlpha);
      return textRatio(pillText(q, true, false), composite(fill, d));
    });
  const weightOnPill = (q: Palette, diskColors: Color[], under: Color[]) => weightOnPillAt(PILL_PULSE_MIN_ALPHA, q, diskColors, under);
  // The whole pulse, its low point to opaque: the lowest frame counts, on both sides.
  const weightOnPillPulse = (q: Palette, diskColors: Color[], under: Color[]) =>
    Math.min(...PULSE_ALPHAS.map((a) => weightOnPillAt(a, q, diskColors, under)));
  const engagedUnitLabel = (q: Palette, diskColors: Color[], under: Color[]) =>
    onEngagedDisk(diskColors, under, (d) => textRatio(withAlpha(q.c.get('textPrimary')!, DIAL.unitLabelAlpha), d));
  const onDisk: Array<[string, (q: Palette, diskColors: Color[], under: Color[]) => number]> = [
    ['dial weight on the engaged disk', weightOnDisk],
    ['WEIGHT ON pill label on the engaged disk', weightOnPill],
    ['WEIGHT ON pill label across its pulse on the engaged disk', weightOnPillPulse],
    ['dial unit label on the engaged disk', engagedUnitLabel],
  ];
  for (const [what, measure] of onDisk) {
    disk.forEach((mine, i) => {
      needVsClassic(
        `${what} ${mine.name}`,
        measure(p, mine.colors, unders),
        measure(classic, classicDisk[i].span, classicUnders),
        CONTRAST.minText
      );
    });
  }

  // Accent ink goes wherever text does: every background, over the canvas and the center glow.
  const classicAll = classicBg.all();
  bg.all().forEach((mine, i) => {
    needVsClassic(
      `accent ink on ${mine.name}`,
      lowest(mine.colors, (col) => textRatio(p.accentInk, col)),
      lowest(classicAll[i].span, (col) => textRatio(classic.accentInk, col)),
      CONTRAST.minLarge
    );
  });
  // A selected chip is the accent tint on a card, so on each card background.
  const classicCards = classicBg.cards();
  bg.cards().forEach((mine, i) => {
    needVsClassic(
      mine.name === 'surface solid' ? 'accent ink on a selected chip' : `accent ink on a selected chip on ${mine.name}`,
      lowest(mine.colors, (col) => textRatio(p.accentInk, composite(p.accentMuted, col))),
      lowest(classicCards[i].span, (col) => textRatio(classic.accentInk, composite(classic.accentMuted, col))),
      CONTRAST.minText
    );
  });
  return out;
}

/** The spotlight's and the disk glow's paint alphas (0 to 255) at full engagement, as Kotlin computes them. */
const SPOTLIGHT_ENGAGED_PAINT_ALPHA = Math.trunc(
  Math.fround(
    Math.min(1, Math.max(0, Math.fround(Math.fround(DIAL.spotlightIdleAlpha) + Math.fround(DIAL.spotlightEngagedGain)))) * 255
  )
);
const DISK_GLOW_PAINT_ALPHA = Math.trunc(Math.fround(DIAL.diskGlowMaxAlpha));
/** The idle spotlight's paint alpha (0 to 255). */
const SPOTLIGHT_IDLE_PAINT_ALPHA = Math.trunc(Math.fround(Math.fround(DIAL.spotlightIdleAlpha) * 255));

/**
 * What shows under the dial's disk at full engagement, as LoadDialView draws it: the [backdrop]
 * (opaque), then the spotlight and the disk glow (both [accentGlow], solid there) at their paint alphas.
 */
function engagedUnderDisk(accentGlow: Color, backdrop: Color): Color {
  const spotlight = composite(withPaintAlpha(accentGlow, SPOTLIGHT_ENGAGED_PAINT_ALPHA), backdrop);
  return composite(withPaintAlpha(accentGlow, DISK_GLOW_PAINT_ALPHA), spotlight);
}

/** [color] drawn by a paint at [paintAlpha] (0 to 255): the two alphas multiply. */
function withPaintAlpha(color: Color, paintAlpha: number): Color {
  const a = Math.min(255, Math.max(0, Math.round((alphaOf(color) * paintAlpha) / 255.0)));
  return ((a << 24) | (color & 0xffffff)) >>> 0;
}

function variantFailures(pack: ThemePack, isDark: boolean): string[] {
  const variant = isDark ? 'dark' : 'light';
  const out: string[] = [];
  const canvas = colorsFor(pack, isDark).get('canvas')!;
  if (alphaOf(canvas) !== 0xff) return [`${variant}: canvas must be opaque`];
  const lum = relativeLuminance(canvas);
  if (isDark && lum > CONTRAST.canvasLuminanceSplit) out.push(`${variant}: canvas is too light for a dark variant`);
  if (!isDark && lum < CONTRAST.canvasLuminanceSplit) out.push(`${variant}: canvas is too dark for a light variant`);

  const first = ACCENT_SWATCHES[0].hex;
  out.push(
    ...surfaceFailures(
      variant,
      resolveVariant(isDark, first, pack),
      resolveVariant(isDark, first, null),
      ACCENT_SWATCHES.map((swatch) => resolveVariant(isDark, swatch.hex, pack).accentGlow)
    )
  );
  for (const swatch of ACCENT_SWATCHES) {
    out.push(
      ...accentFailuresFor(
        `${variant}, ${swatch.name}`,
        resolveVariant(isDark, swatch.hex, pack),
        resolveVariant(isDark, swatch.hex, null)
      )
    );
  }
  return out;
}

/** Why [pack] fails the contrast check, one line per failed check; empty when it passes. */
export function validatorFailures(pack: ThemePack): string[] {
  const out = variantFailures(pack, true);
  if (pack.light !== null) out.push(...variantFailures(pack, false));
  return out;
}

/**
 * Why the accent [accentHex] (a custom hex that isn't a swatch, say) is hard to read with [pack] in
 * the dark ([isDark]) or light variant; empty when it reads well enough. Advice, not a rejection.
 */
export function accentAdvice(pack: ThemePack, isDark: boolean, accentHex: string): string[] {
  const label = isDark ? `dark, ${accentHex}` : `light, ${accentHex}`;
  const p = resolveVariant(isDark, accentHex, pack);
  // Besides the accent checks, the idle dial over this accent's spotlight and glow, idle and as
  // weight goes off (the pack passed it with each swatch's).
  const idle = idleDiskChecks(p, [p.accentGlow])
    .filter(([, ratio]) => ratio < CONTRAST.minText)
    .map(([what, ratio]) => `${label}: ${what} is ${javaFixed2(ratio)}:1, needs ${javaFixed2(CONTRAST.minText)}:1`);
  return [...accentFailuresFor(label, p, resolveVariant(isDark, accentHex, null)), ...idle];
}

// --- Parse and serialize ---------------------------------------------------------------------

function rejected(reason: string, failures: string[] = []): ThemePackParseResult {
  return { ok: false, reason, failures };
}

function stringField(obj: Map<string, JsonValue>, key: string): string | null {
  const v = obj.get(key);
  return v?.kind === 'string' ? v.value : null;
}

function intField(obj: Map<string, JsonValue>, key: string): number | null {
  const v = obj.get(key);
  return v?.kind === 'number' ? plainInt(v.literal) : null;
}

type VariantResult = { ok: true; colors: Variant | null } | { ok: false; reason: string };

function parseVariant(element: JsonValue | undefined, field: string): VariantResult {
  if (element === undefined || element.kind === 'null') return { ok: true, colors: null };
  if (element.kind !== 'object') return { ok: false, reason: `${field} must be an object of colors` };
  const colors: Variant = new Map();
  for (const [jsonKey, value] of element.entries) {
    if (!COLOR_KEY_SET.has(jsonKey)) continue;
    const color = value.kind === 'string' ? parseHexColor(value.value) : null;
    if (color === null) return { ok: false, reason: `${field}.${jsonKey} must be a #RRGGBB or #AARRGGBB color` };
    colors.set(jsonKey as ColorKey, color);
  }
  return { ok: true, colors };
}

type ChoiceResult = { ok: true; value: string | null } | { ok: false; reason: string };

/** root[section][field] as text: absent or null is null; a section that isn't an object or a field that isn't text is a rejection. */
function parseChoice(root: Map<string, JsonValue>, section: string, field: string): ChoiceResult {
  const element = root.get(section);
  if (element === undefined || element.kind === 'null') return { ok: true, value: null };
  if (element.kind !== 'object') return { ok: false, reason: `${section} must be an object` };
  const value = element.entries.get(field);
  if (value === undefined || value.kind === 'null') return { ok: true, value: null };
  if (value.kind !== 'string') return { ok: false, reason: `${section}.${field} must be text` };
  return { ok: true, value: value.value };
}

/** Reads and checks a pack file, exactly as the kiosk's ThemePackCodec.parse does. */
export function parseThemePack(text: string): ThemePackParseResult {
  // Every character is at least one UTF-8 byte, so a long text is over the cap without encoding it.
  if (text.length > MAX_BYTES || javaUtf8Length(text) > MAX_BYTES) return rejected('larger than 64 KiB');
  const parsed = parseStrictJson(text);
  if (parsed === null || parsed.kind !== 'object') return rejected('not a JSON object');
  // Half of a surrogate pair (a broken escape, say) can't be stored or shown as text.
  if (hasLoneSurrogateText(text) || hasLoneSurrogate(parsed)) return rejected(LONE_SURROGATE);
  const root = parsed.entries;

  if (stringField(root, 'format') !== FORMAT) return rejected(`format must be "${FORMAT}"`);
  if (intField(root, 'schemaVersion') !== SCHEMA_VERSION) return rejected(`schemaVersion must be ${SCHEMA_VERSION}`);

  const id = stringField(root, 'id');
  if (id === null || !ID_PATTERN.test(id)) {
    return rejected('id must be 1-40 lowercase letters, digits or dashes, starting with a letter or digit');
  }
  if (BUILT_IN_ID_SET.has(id)) return rejected(`id "${id}" belongs to a built-in pack`);
  const rawName = stringField(root, 'name');
  const name = rawName === null ? null : kotlinTrim(rawName);
  if (name === null || name.length === 0 || name.length > MAX_NAME_LENGTH) {
    return rejected(`name must be 1-${MAX_NAME_LENGTH} characters`);
  }
  if (hasHiddenCharacters(name)) return rejected('name must not contain control or text-direction characters');
  if (!hasVisibleCharacter(name)) return rejected('name must contain a visible character');
  const version = intField(root, 'version');
  if (version === null || version < 1) return rejected('version must be a whole number of at least 1');
  let author = '';
  const a = root.get('author');
  if (a !== undefined && a.kind !== 'null') {
    if (a.kind !== 'string') return rejected('author must be text');
    author = kotlinTrim(a.value);
  }
  if (author.length > MAX_AUTHOR_LENGTH) return rejected(`author must be at most ${MAX_AUTHOR_LENGTH} characters`);
  if (hasHiddenCharacters(author)) return rejected('author must not contain control or text-direction characters');
  if (author.length > 0 && !hasVisibleCharacter(author)) return rejected('author must contain a visible character');

  const darkResult = parseVariant(root.get('dark'), 'dark');
  if (!darkResult.ok) return rejected(darkResult.reason);
  if (darkResult.colors === null) return rejected('dark is required');
  const lightResult = parseVariant(root.get('light'), 'light');
  if (!lightResult.ok) return rejected(lightResult.reason);

  const warnings: string[] = [];
  const font = parseChoice(root, 'typography', 'family');
  if (!font.ok) return rejected(font.reason);
  let fontFamily = DEFAULT_FONT_FAMILY as string;
  if (font.value !== null) {
    if (FONT_FAMILY_IDS.has(font.value)) fontFamily = font.value;
    else warnings.push(UNKNOWN_FONT_WARNING);
  }
  const corner = parseChoice(root, 'shape', 'corners');
  if (!corner.ok) return rejected(corner.reason);
  let corners = DEFAULT_CORNERS as string;
  if (corner.value !== null) {
    if (CORNER_IDS.has(corner.value)) corners = corner.value;
    else warnings.push(UNKNOWN_CORNERS_WARNING);
  }

  const pack: ThemePack = {
    id,
    name,
    version,
    author,
    dark: darkResult.colors,
    light: lightResult.colors,
    fontFamily,
    corners,
    unknownFontFamilyId: font.value !== null && !FONT_FAMILY_IDS.has(font.value) ? font.value : null,
    unknownCornersId: corner.value !== null && !CORNER_IDS.has(corner.value) ? corner.value : null,
  };
  const failures = validatorFailures(pack);
  if (failures.length > 0) {
    const more = failures.length > 3 ? ` (and ${failures.length - 3} more)` : '';
    return rejected('contrast check failed: ' + failures.slice(0, 3).join('; ') + more, failures);
  }
  return { ok: true, pack, warnings };
}

/** A pretty-printed JSON object the way kotlinx.serialization writes one (4-space indent, `{}` when empty). */
type Pretty = string | number | Array<[string, Pretty]>;

function pretty(value: Pretty, indent: string): string {
  if (typeof value === 'number') return String(value);
  if (typeof value === 'string') return quoteJsonString(value);
  if (value.length === 0) return '{}';
  const inner = indent + '    ';
  return '{\n' + value.map(([k, v]) => inner + quoteJsonString(k) + ': ' + pretty(v, inner)).join(',\n') + '\n' + indent + '}';
}

function variantEntries(colors: Variant): Array<[string, Pretty]> {
  const out: Array<[string, Pretty]> = [];
  for (const key of COLOR_KEYS) {
    const c = colors.get(key);
    if (c !== undefined) out.push([key, formatHexColor(c)]);
  }
  return out;
}

/** [pack] as the kiosk's ThemePackCodec.serialize writes it (byte for byte), or null when over [MAX_BYTES]. */
export function serializeThemePack(pack: ThemePack): string | null {
  const entries: Array<[string, Pretty]> = [
    ['format', FORMAT],
    ['schemaVersion', SCHEMA_VERSION],
    ['id', pack.id],
    ['name', pack.name],
    ['version', pack.version],
    ['author', pack.author],
    ['dark', variantEntries(pack.dark)],
  ];
  if (pack.light !== null) entries.push(['light', variantEntries(pack.light)]);
  // An unknown value read from the file is written back while the field is still the default.
  const family = pack.fontFamily !== DEFAULT_FONT_FAMILY ? pack.fontFamily : pack.unknownFontFamilyId ?? null;
  if (family !== null) entries.push(['typography', [['family', family]]]);
  const corners = pack.corners !== DEFAULT_CORNERS ? pack.corners : pack.unknownCornersId ?? null;
  if (corners !== null) entries.push(['shape', [['corners', corners]]]);
  const text = pretty(entries, '');
  return javaUtf8Length(text) <= MAX_BYTES ? text : null;
}
