/**
 * The constants of the kiosk's theme pack codec and contrast check (packages/android-kiosk
 * `theme/`), mirrored for the TypeScript port. `packages/theme-packs/constants.json` is generated from
 * the Kotlin source, and `tests/themePackParity.test.ts` fails when anything here differs from it, so
 * a change on the kiosk shows up here as a failing test rather than as a silent drift.
 */

export const FORMAT = 'swonal-theme';
export const SCHEMA_VERSION = 1;
/** The size cap, on the UTF-8 bytes of the JSON text. */
export const MAX_BYTES = 64 * 1024;
export const MAX_NAME_LENGTH = 40;
export const MAX_AUTHOR_LENGTH = 60;

export const UNKNOWN_FONT_WARNING = 'typography.family is not a font this app has, so Inter is used';
/** Any key or text in the file holding half of a UTF-16 surrogate pair (e.g. an unpaired escape). */
export const LONE_SURROGATE =
  'text must not contain a lone surrogate (half of a character pair, as an unpaired escape writes)';
export const UNKNOWN_CORNERS_WARNING =
  'shape.corners is not a corner style this app has, so standard corners are used';

export const COLOR_KEYS = [
  'canvas',
  'canvasCenter',
  'surfaceTop',
  'surfaceBottom',
  'surfaceSolid',
  'elevated',
  'secondaryBar',
  'dialog',
  'textPrimary',
  'textMuted',
  'borderSubtle',
  'borderTopHighlight',
  'borderBottomFade',
  'gridLine',
  'notchTick',
  'dialIdleCenter',
  'dialIdleMid',
  'dialIdleEdge',
] as const;
export type ColorKey = (typeof COLOR_KEYS)[number];
export const COLOR_KEY_SET: ReadonlySet<string> = new Set(COLOR_KEYS);

export const FONT_FAMILIES = [
  { id: 'inter', displayName: 'Inter' },
  { id: 'atkinson-hyperlegible-next', displayName: 'Atkinson Hyperlegible' },
  { id: 'barlow', displayName: 'Barlow' },
] as const;
export const DEFAULT_FONT_FAMILY = 'inter';
export const FONT_FAMILY_IDS: ReadonlySet<string> = new Set(FONT_FAMILIES.map((f) => f.id));

export const CORNERS = [
  { id: 'sharp', displayName: 'Sharp corners' },
  { id: 'standard', displayName: 'Standard corners' },
  { id: 'round', displayName: 'Round corners' },
] as const;
export const DEFAULT_CORNERS = 'standard';
export const CORNER_IDS: ReadonlySet<string> = new Set(CORNERS.map((c) => c.id));

/** Ids a pack file may not use, so a file can never stand in for a built-in. */
export const BUILT_IN_IDS = ['classic', 'graphite', 'midnight', 'high-contrast'] as const;
export const BUILT_IN_ID_SET: ReadonlySet<string> = new Set(BUILT_IN_IDS);

type Colors = Record<ColorKey, string>;

/** Classic: today's palette, what every color a pack leaves out falls back to. */
export const CLASSIC: { dark: Colors; light: Colors } = {
  dark: {
    canvas: '#06090E',
    canvasCenter: '#0A101D',
    surfaceTop: '#E0101726',
    surfaceBottom: '#EB0A0F1A',
    surfaceSolid: '#F00C121E',
    elevated: '#B81A2438',
    secondaryBar: '#C7121A2A',
    dialog: '#F50A0F19',
    textPrimary: '#F8FAFC',
    textMuted: '#94A3B8',
    borderSubtle: '#12FFFFFF',
    borderTopHighlight: '#24FFFFFF',
    borderBottomFade: '#08FFFFFF',
    gridLine: '#0CFFFFFF',
    notchTick: '#40FFFFFF',
    dialIdleCenter: '#F21C273C',
    dialIdleMid: '#FA0C121E',
    dialIdleEdge: '#070A12',
  },
  light: {
    canvas: '#E9EEF5',
    canvasCenter: '#FFFFFF',
    surfaceTop: '#F5FFFFFF',
    surfaceBottom: '#F0F7F9FC',
    surfaceSolid: '#F7FFFFFF',
    elevated: '#D9E2E8F0',
    secondaryBar: '#E0EEF2F8',
    dialog: '#F7FFFFFF',
    textPrimary: '#0F172A',
    textMuted: '#475569',
    borderSubtle: '#290F172A',
    borderTopHighlight: '#240F172A',
    borderBottomFade: '#380F172A',
    gridLine: '#090F172A',
    notchTick: '#400F172A',
    dialIdleCenter: '#FFFFFF',
    dialIdleMid: '#F1F5F9',
    dialIdleEdge: '#E2E8F0',
  },
};

export const CONTRAST = {
  /** Body text (WCAG AA). */
  minText: 4.5,
  /** Large or bold text, and icons (WCAG AA). */
  minLarge: 3.0,
  /** A dark variant's canvas must be at most this light, a light variant's at least. */
  canvasLuminanceSplit: 0.18,
  /** "vs Classic": at least the target, or this share of Classic's ratio with the same accent. */
  classicShare: 0.9,
  /** Each gradient segment is measured at its stops and at k / gradientSteps between them. */
  gradientSteps: 8,
} as const;

/** The load dial's alphas (Kotlin Floats, as the exact doubles they are; use them through Math.fround). */
export const DIAL = {
  unitLabelAlpha: 0.800000011920929,
  idleMajorTickAlpha: 0.3400000035762787,
  pillPulseMinAlpha: 0.6399999856948853,
  /** The spotlight behind the dial is drawn at paint alpha idle + engagedFactor * gain (0.95 engaged). */
  spotlightIdleAlpha: 0.25,
  spotlightEngagedGain: 0.699999988079071,
  /** The engaged disk's glow is drawn at paint alpha engagedFactor * this (of 255). */
  diskGlowMaxAlpha: 220,
} as const;

type Fixed = {
  warningBg: string;
  warningText: string;
  criticalBg: string;
  criticalText: string;
  successBg: string;
  successText: string;
  dialPillIdleBg: string;
  dialPillIdleText: string;
  awardGoldInk: string;
};

/** Each mode's fixed colors: the same in every pack (safety colors, the WEIGHT OFF pill, award gold). */
export const FIXED: { dark: Fixed; light: Fixed } = {
  dark: {
    warningBg: '#26F59E0B',
    warningText: '#FBBF24',
    criticalBg: '#26EF4444',
    criticalText: '#FCA5A5',
    successBg: '#4010B981',
    successText: '#6EE7B7',
    dialPillIdleBg: '#B81A2438',
    dialPillIdleText: '#F8FAFC',
    awardGoldInk: '#FFC94D',
  },
  light: {
    warningBg: '#2EF59E0B',
    warningText: '#78350F',
    criticalBg: '#24EF4444',
    criticalText: '#991B1B',
    successBg: '#3310B981',
    successText: '#065F46',
    dialPillIdleBg: '#D9E2E8F0',
    dialPillIdleText: '#0F172A',
    awardGoldInk: '#8C743C',
  },
};

/** The accent swatches every pack is checked with, in the kiosk's order. */
export const ACCENT_SWATCHES = [
  { name: 'Electric Cyan', hex: '#00F0FF' },
  { name: 'Hyper Pink', hex: '#FF007A' },
  { name: 'Volt Lime', hex: '#CCFF00' },
  { name: 'Blaze Orange', hex: '#FF5500' },
  { name: 'Ultra Violet', hex: '#8B5CF6' },
  { name: 'Emerald Green', hex: '#10B981' },
  { name: 'Crimson Red', hex: '#EF4444' },
  { name: 'Dark Blue', hex: '#1D4ED8' },
] as const;

/** The household library's limits. */
export const LIBRARY = {
  maxThemes: 24,
  maxTombstones: 100,
} as const;
