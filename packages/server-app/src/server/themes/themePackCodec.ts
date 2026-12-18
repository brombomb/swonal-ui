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

/** At least one character that draws something: not whitespace (as Kotlin's) and not a joiner on its own. */
function hasVisibleCharacter(text: string): boolean {
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    if (!KOTLIN_WS.test(text[i]) && c !== 0x200c && c !== 0x200d) return true;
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

class Backgrounds {
  canvas: Color;
  canvasCenter: Color;
  surfaceTop: Color;
  surfaceBottom: Color;
  surfaceSolid: Color;
  elevated: Color;
  elevatedOnCard: Color;
  private elevatedOnCardTop: Color;
  private elevatedOnCardBottom: Color;
  secondaryBar: Color;
  dialog: Color;
  private onCanvasCenter: Array<[string, Color]>;
  private cardsOnCenter: Array<[string, Color]>;
  constructor(p: Palette) {
    const c = (k: ColorKey) => p.c.get(k)!;
    this.canvas = c('canvas');
    this.canvasCenter = composite(c('canvasCenter'), this.canvas);
    this.surfaceTop = composite(c('surfaceTop'), this.canvas);
    this.surfaceBottom = composite(c('surfaceBottom'), this.canvas);
    this.surfaceSolid = composite(c('surfaceSolid'), this.canvas);
    this.elevated = composite(c('elevated'), this.canvas);
    this.elevatedOnCard = composite(c('elevated'), this.surfaceSolid);
    this.elevatedOnCardTop = composite(c('elevated'), this.surfaceTop);
    this.elevatedOnCardBottom = composite(c('elevated'), this.surfaceBottom);
    this.secondaryBar = composite(c('secondaryBar'), this.canvas);
    this.dialog = composite(c('dialog'), this.canvas);

    // The backdrop is a radial gradient from the canvas center glow to the canvas, so the
    // translucent cards, pills, bar and dialogs on it are also measured over the glow.
    const topOnCenter = composite(c('surfaceTop'), this.canvasCenter);
    const bottomOnCenter = composite(c('surfaceBottom'), this.canvasCenter);
    const solidOnCenter = composite(c('surfaceSolid'), this.canvasCenter);
    this.onCanvasCenter = [
      ['surface top over the canvas center', topOnCenter],
      ['surface bottom over the canvas center', bottomOnCenter],
      ['surface solid over the canvas center', solidOnCenter],
      ['elevated over the canvas center', composite(c('elevated'), this.canvasCenter)],
      ['elevated on a card over the canvas center', composite(c('elevated'), solidOnCenter)],
      ['elevated on a card top over the canvas center', composite(c('elevated'), topOnCenter)],
      ['elevated on a card bottom over the canvas center', composite(c('elevated'), bottomOnCenter)],
      ['secondary bar over the canvas center', composite(c('secondaryBar'), this.canvasCenter)],
      ['dialog over the canvas center', composite(c('dialog'), this.canvasCenter)],
    ];
    this.cardsOnCenter = [
      ['surface top over the canvas center', topOnCenter],
      ['surface bottom over the canvas center', bottomOnCenter],
      ['surface solid over the canvas center', solidOnCenter],
    ];
  }

  /** The card backgrounds (a selected chip sits on one), by name, over the canvas and the center glow. */
  cards(): Array<[string, Color]> {
    return [
      ['surface solid', this.surfaceSolid],
      ['surface top', this.surfaceTop],
      ['surface bottom', this.surfaceBottom],
      ...this.cardsOnCenter,
    ];
  }

  /** Every background text can sit on, by name. */
  all(): Array<[string, Color]> {
    return [
      ['canvas', this.canvas],
      ['canvas center', this.canvasCenter],
      ['surface top', this.surfaceTop],
      ['surface bottom', this.surfaceBottom],
      ['surface solid', this.surfaceSolid],
      ['elevated', this.elevated],
      ['elevated on a card', this.elevatedOnCard],
      ['elevated on a card top', this.elevatedOnCardTop],
      ['elevated on a card bottom', this.elevatedOnCardBottom],
      ['secondary bar', this.secondaryBar],
      ['dialog', this.dialog],
      ...this.onCanvasCenter,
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
 * The idle dial's text and pills at each idle disk stop, each by its lowest ratio over what
 * LoadDialView draws beneath the disk: the backdrop (anywhere between the canvas and the center
 * glow) alone and with the idle spotlight of each of [spotlights] (accentGlow colors). A translucent
 * disk shows them through. All need CONTRAST.minText.
 */
function idleDiskChecks(p: Palette, spotlights: Color[]): Array<[string, number]> {
  const bg = new Backgrounds(p);
  const textPrimary = p.c.get('textPrimary')!;
  const unitLabel = withAlpha(textPrimary, DIAL.unitLabelAlpha);
  const weightOffFill = pillFill(p, false, false, 1);
  const weightOffText = pillText(p, false, false);
  const unknownFill = pillFill(p, false, true, 1);
  const unknownText = pillText(p, false, true);
  const stops: Array<[string, Color]> = [
    ['center', p.c.get('dialIdleCenter')!],
    ['mid', p.c.get('dialIdleMid')!],
    ['edge', p.c.get('dialIdleEdge')!],
  ];
  const underIdleDisk = [bg.canvas, bg.canvasCenter].flatMap((backdrop) => [
    backdrop,
    ...spotlights.map((glow) => composite(withPaintAlpha(glow, SPOTLIGHT_IDLE_PAINT_ALPHA), backdrop)),
  ]);
  return stops.flatMap(([name, stop]): Array<[string, number]> => {
    const lowest = (measure: (disk: Color) => number) =>
      Math.min(...underIdleDisk.map((under) => measure(composite(stop, under))));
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
  for (const [name, color] of bg.all()) {
    need(`textPrimary on ${name}`, textRatio(textPrimary, color), CONTRAST.minText);
    need(`textMuted on ${name}`, textRatio(textMuted, color), CONTRAST.minText);
  }

  for (const [what, ratio] of idleDiskChecks(p, spotlights)) need(what, ratio, CONTRAST.minText);
  // The tick ring sits outside the spotlight's colored part, on the backdrop: both ends of it.
  const tickRing = (q: Palette, backdrop: Color) =>
    textRatio(withAlpha(q.c.get('textMuted')!, DIAL.idleMajorTickAlpha), backdrop);
  const classicBg = new Backgrounds(classic);
  need('idle tick ring on canvas', tickRing(p, bg.canvas), tickRing(classic, classicBg.canvas) * CONTRAST.classicShare);
  need(
    'idle tick ring on canvas center',
    tickRing(p, bg.canvasCenter),
    tickRing(classic, classicBg.canvasCenter) * CONTRAST.classicShare
  );

  for (const [name, color] of bg.all()) {
    need(`warning text on ${name}`, textRatio(p.warningText, composite(p.warningBg, color)), CONTRAST.minText);
    need(`critical text on ${name}`, textRatio(p.criticalText, composite(p.criticalBg, color)), CONTRAST.minText);
    need(`success text on ${name}`, textRatio(p.successText, composite(p.successBg, color)), CONTRAST.minText);
  }
  need('award gold on a dialog', textRatio(p.goldInk, bg.dialog), CONTRAST.minLarge);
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
  // The weight number on the bare accent tint (before the glow comes up), over both ends of the
  // backdrop's gradient: 4.5:1 whatever Classic does.
  need(
    'dial weight on the engaged disk',
    Math.min(
      ...[bg.canvas, bg.canvasCenter].map((backdrop) => textRatio(p.c.get('textPrimary')!, composite(p.accentMuted, backdrop)))
    ),
    CONTRAST.minText
  );

  // What sits on the engaged disk, measured at the disk's center and edge stops over what
  // LoadDialView draws beneath the disk: the backdrop alone (as engagement starts) and with the
  // accent spotlight and disk glow at full engagement. The backdrop under the dial lies between
  // the canvas and the center glow, so both ends count. The lowest ratio is the one checked.
  const onEngagedDisk = (q: Palette, stop: Color, measure: (disk: Color) => number) => {
    const qBg = new Backgrounds(q);
    const unders = [qBg.canvas, qBg.canvasCenter].flatMap((backdrop) => [backdrop, engagedUnderDisk(q, backdrop)]);
    return Math.min(...unders.map((under) => measure(composite(stop, under))));
  };
  const weightOnDisk = (q: Palette, stop: Color) => onEngagedDisk(q, stop, (disk) => textRatio(q.c.get('textPrimary')!, disk));
  const weightOnPill = (q: Palette, stop: Color) =>
    onEngagedDisk(q, stop, (disk) => {
      const fill = pillFill(q, true, false, PILL_PULSE_MIN_ALPHA);
      return textRatio(pillText(q, true, false), composite(fill, disk));
    });
  const engagedUnitLabel = (q: Palette, stop: Color) =>
    onEngagedDisk(q, stop, (disk) => textRatio(withAlpha(q.c.get('textPrimary')!, DIAL.unitLabelAlpha), disk));
  const stops = [p.accentMuted, p.c.get('surfaceSolid')!];
  const classicStops = [classic.accentMuted, classic.c.get('surfaceSolid')!];
  const onDisk: Array<[string, (q: Palette, stop: Color) => number]> = [
    ['dial weight on the engaged disk', weightOnDisk],
    ['WEIGHT ON pill label on the engaged disk', weightOnPill],
    ['dial unit label on the engaged disk', engagedUnitLabel],
  ];
  for (const [what, measure] of onDisk) {
    ['center', 'edge'].forEach((name, i) => {
      needVsClassic(`${what} ${name}`, measure(p, stops[i]), measure(classic, classicStops[i]), CONTRAST.minText);
    });
  }

  // Accent ink goes wherever text does: every background, over the canvas and the center glow.
  const classicAll = classicBg.all();
  bg.all().forEach(([name, color], i) => {
    needVsClassic(
      `accent ink on ${name}`,
      textRatio(p.accentInk, color),
      textRatio(classic.accentInk, classicAll[i][1]),
      CONTRAST.minLarge
    );
  });
  // A selected chip is the accent tint on a card, so on each card background.
  const classicCards = classicBg.cards();
  bg.cards().forEach(([name, color], i) => {
    needVsClassic(
      name === 'surface solid' ? 'accent ink on a selected chip' : `accent ink on a selected chip on ${name}`,
      textRatio(p.accentInk, composite(p.accentMuted, color)),
      textRatio(classic.accentInk, composite(classic.accentMuted, classicCards[i][1])),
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
 * What shows under the engaged disk's center at full engagement, as LoadDialView draws it: the
 * [backdrop] (opaque), then the spotlight and the disk glow (both accentGlow, solid there) at their
 * paint alphas.
 */
function engagedUnderDisk(q: Palette, backdrop: Color): Color {
  const spotlight = composite(withPaintAlpha(q.accentGlow, SPOTLIGHT_ENGAGED_PAINT_ALPHA), backdrop);
  return composite(withPaintAlpha(q.accentGlow, DISK_GLOW_PAINT_ALPHA), spotlight);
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
  // Besides the accent checks, the idle dial over this accent's idle spotlight (the pack passed it
  // with each swatch's).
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
