import { z } from 'zod';

/** Same cap as the kiosk (`WorkoutLayoutCodec.MAX_CHARS`): a full layout is well under 1 KiB. */
export const SCREEN_PREFS_MAX_CHARS = 4096;

/**
 * A lifter's Workout Screen layout, as the kiosk stores it (`WorkoutLayoutCodec` in the Android kiosk):
 * `{"v":1,"cards":{"upNext":{"mode":"hidden"}}}`, only cards set away from their default. The server
 * checks the shape and size only. Cards, modes and other fields it doesn't know pass through untouched,
 * so a newer kiosk's or Companion's values survive this server, and each kiosk ignores what it can't show.
 */
export const ScreenPrefsSchema = z
  .looseObject({
    v: z.number().int().min(1),
    cards: z.record(z.string(), z.unknown()),
  })
  .refine((value) => JSON.stringify(value).length <= SCREEN_PREFS_MAX_CHARS, {
    message: `screenPrefs must be at most ${SCREEN_PREFS_MAX_CHARS} characters as JSON`,
  })
  // A lone surrogate is counted as 6 characters here (JSON.stringify escapes it) and 1 on the kiosk, so the
  // two sides' size rules would differ: refused on both.
  .refine((value) => !hasLoneSurrogate(value), { message: 'screenPrefs must not contain lone surrogates' });

export type ScreenPrefs = z.infer<typeof ScreenPrefsSchema>;

/**
 * Initial Workout Screen layout written for newly created lifter profiles: starts with the cleaner
 * weight dial (cable travel bars hidden), while existing profiles without an explicit setting keep
 * cable travel bars shown on upgrade.
 */
export const NEW_LIFTER_SCREEN_PREFS: ScreenPrefs = {
  v: 1,
  cards: { cableBars: { mode: 'hidden' } },
};

const LONE_SURROGATE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/;

/** Whether any string in [value] (keys included) has a surrogate code unit that isn't half of a pair. */
export function hasLoneSurrogate(value: unknown): boolean {
  if (typeof value === 'string') return LONE_SURROGATE.test(value);
  if (Array.isArray(value)) return value.some(hasLoneSurrogate);
  if (value && typeof value === 'object') {
    return Object.entries(value).some(([k, v]) => LONE_SURROGATE.test(k) || hasLoneSurrogate(v));
  }
  return false;
}

/** [value] if it is a Workout Screen layout ([ScreenPrefsSchema]), else undefined. */
export function parseScreenPrefs(value: unknown): ScreenPrefs | undefined {
  const parsed = ScreenPrefsSchema.safeParse(value);
  return parsed.success ? parsed.data : undefined;
}

/** A stored `User.screenPrefsJson` read back; null for none (or, defensively, anything unreadable). */
export function readStoredScreenPrefs(json: string | null | undefined): ScreenPrefs | null {
  if (!json) return null;
  try {
    return parseScreenPrefs(JSON.parse(json)) ?? null;
  } catch {
    return null;
  }
}

/** The largest layout revision (ms, about the year 5138); the kiosk's limit too. */
export const MAX_SCREEN_PREFS_REVISION = 100_000_000_000_000;

/** [value] if it is a layout revision: a whole number of ms from 0 to the limit, else undefined. */
export function toScreenPrefsRevision(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= MAX_SCREEN_PREFS_REVISION
    ? value
    : undefined;
}

/** The sync field's revision, lenient like the value: anything else is left out. */
export const SyncScreenPrefsRevisionField = z.unknown().optional().transform(toScreenPrefsRevision);

/** The revision for a new layout from the Companion: now, but always after [stored], so it wins over a clock running ahead. */
export function nextScreenPrefsRevision(stored: number | null | undefined, nowMs = Date.now()): number {
  return Math.max(nowMs, (toScreenPrefsRevision(stored) ?? 0) + 1);
}

/**
 * The sync field: optional and lenient. Left out or null (an older peer, or a kiosk that never set one)
 * keeps the stored layout. A value that isn't a layout is dropped the same way rather than failing the
 * whole push, as the kiosk drops one from a pull.
 */
export const SyncScreenPrefsField = z
  .unknown()
  .optional()
  .transform((value) => (value == null ? undefined : parseScreenPrefs(value)));
