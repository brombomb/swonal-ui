import type { Exercise, HevyWeightMode } from '../types';

const STOP_WORDS = new Set([
  'the',
  'of',
  'with',
  'to',
  'on',
  'in',
  'and',
  'dumbbell',
  'barbell',
  'cable',
  'machine',
  'weighted',
  'band',
  'smith',
  'off',
  'tonal',
]);

const SYNONYM_MAP: Record<string, string[]> = {
  shoulder: ['overhead', 'shoulder'],
  overhead: ['overhead', 'shoulder'],
  pushdown: ['extension', 'triceps', 'tricep'],
  tricep: ['tricep', 'triceps'],
  triceps: ['tricep', 'triceps'],
  bicep: ['bicep', 'biceps'],
  biceps: ['bicep', 'biceps'],
  pulldown: ['pulldown', 'lat'],
  pinwheel: ['hammer', 'curl'],
  twist: ['chop', 'rotational', 'woodchopper'],
  russian: ['rotational', 'chop', 'woodchopper'],
  crunch: ['crunch', 'ab', 'core'],
  calf: ['calf', 'raise'],
  rdl: ['romanian', 'deadlift', 'rdl'],
  romanian: ['romanian', 'deadlift', 'rdl'],
  chest: ['chest', 'bench'],
  bench: ['bench', 'chest'],
  single: ['single', 'one'],
  arm: ['arm'],
  sumo: ['sumo', 'squat', 'deadlift'],
  incline: ['incline', 'row', 'bench', 'chest'],
};

function tokenize(raw: string): string[] {
  return raw
    .replace(/\([^)]*\)/g, ' ')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ')
    .trim()
    .split(/\s+/)
    .filter((w) => w.length > 0 && !STOP_WORDS.has(w));
}

function expandTokens(tokens: string[]): Set<string> {
  const out = new Set<string>();
  for (const t of tokens) {
    out.add(t);
    if (Object.prototype.hasOwnProperty.call(SYNONYM_MAP, t)) {
      for (const s of SYNONYM_MAP[t]) out.add(s);
    }
  }
  return out;
}

function normalizedTitle(raw: string): string {
  return raw
    .replace(/\([^)]*\)/g, ' ')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
}

/**
 * Suggests the most similar on-Tonal exercises from Swonal's library for a given Hevy exercise,
 * prioritizing built-in Tonal catalog exercises (`catalogKey != null`, `place !== 'off-tonal'`).
 */
export function suggestTonalAlternatives(
  hevyTitle: string,
  exercises: Exercise[],
  limit = 4
): Exercise[] {
  const tonalExercises = exercises.filter((ex) => ex.place !== 'off-tonal');
  if (tonalExercises.length === 0) return [];

  const lowerHevy = hevyTitle.trim().toLowerCase();
  const baseNorm = normalizedTitle(hevyTitle);
  const rawTokens = tokenize(hevyTitle);
  if (rawTokens.length === 0) return [];
  const expandedHevy = expandTokens(rawTokens);

  const wantsSingle = /(single[- ]arm|one[- ]arm|unilateral|single[- ]leg|bulgarian)/.test(lowerHevy);
  const wantsBar = /(barbell|straight bar|lat pulldown)/.test(lowerHevy);
  const wantsRope = /(rope|hammer|pushdown|overhead tricep)/.test(lowerHevy);
  const wantsIncline = lowerHevy.includes('incline');
  const wantsDecline = lowerHevy.includes('decline');

  const scored: Array<{ ex: Exercise; score: number }> = [];

  for (const ex of tonalExercises) {
    // Skip custom Hevy imports that duplicate the same title — we want real Tonal alternatives.
    if (!ex.catalogKey && (ex.notes ?? '').startsWith('Imported from Hevy')) continue;

    const exNorm = normalizedTitle(ex.name);
    const exTokens = tokenize(ex.name);
    if (exTokens.length === 0) continue;
    const expandedEx = expandTokens(exTokens);

    let score = 0;

    if (exNorm === baseNorm) {
      score += 100;
    } else if (exNorm.includes(baseNorm) || baseNorm.includes(exNorm)) {
      score += 45;
    }

    // Direct token matches (weighted higher than synonym matches)
    let directHits = 0;
    for (const t of rawTokens) {
      if (exTokens.includes(t)) {
        directHits++;
        score += 22;
      } else if (expandedEx.has(t)) {
        score += 12;
      }
    }

    // Reverse synonym hits (e.g. "shoulder press" -> "overhead press")
    let synHits = 0;
    for (const et of exTokens) {
      if (!rawTokens.includes(et) && expandedHevy.has(et)) {
        synHits++;
        score += 14;
      }
    }

    if (directHits === 0 && synHits === 0) continue;

    // Require meaningful overlap so unrelated single-word hits like "raise" or "press" stay relevant
    const overlapRatio = (directHits + synHits * 0.7) / Math.max(rawTokens.length, exTokens.length);
    score += overlapRatio * 30;

    // Preference bonuses & light mismatch penalties
    if (ex.catalogKey) score += 8;
    const exIsSingle = ex.sides === 'one-side' || ex.unilateral || exNorm.includes('single');
    if (wantsSingle && exIsSingle) score += 16;
    if (!wantsSingle && exIsSingle) score -= 12;
    if (wantsBar && ex.accessory === 'BAR') score += 14;
    if (wantsRope && ex.accessory === 'ROPE') score += 14;
    if (wantsIncline && exNorm.includes('incline')) score += 18;
    if (wantsDecline && exNorm.includes('decline')) score += 18;
    if (wantsIncline && exNorm.includes('decline')) score -= 15;
    if (wantsDecline && exNorm.includes('incline')) score -= 15;

    // Penalize unrelated compound extras (e.g. "with Hip Internal Rotation" or "with Triceps Extension")
    const extraTokens = exTokens.filter((t) => !expandedHevy.has(t)).length;
    score -= extraTokens * 4;

    if (score >= 22) {
      scored.push({ ex, score });
    }
  }

  scored.sort((a, b) => b.score - a.score || a.ex.name.localeCompare(b.ex.name));
  return scored.slice(0, limit).map((s) => s.ex);
}

/**
 * Preserves the Hevy source weight interpretation (`per_arm` vs `total`) when changing the
 * target Swonal exercise, because `weightMode` describes how Hevy logged the source weight
 * rather than the destination Tonal attachment.
 */
export function suggestedWeightModeForSwonalExercise(
  _ex: Pick<Exercise, 'accessory' | 'sides' | 'unilateral' | 'place'>,
  currentMode: HevyWeightMode
): HevyWeightMode {
  return currentMode;
}

export const HEVY_KG_TO_LB = 1 / 0.45359237;
const MIN_TONAL_WEIGHT_LB = 5;
const MIN_OFF_TONAL_WEIGHT_LB = 0.5;
const MAX_STORED_WEIGHT_LB = 200;

/**
 * Mirrors Kotlin `HevyWeightConverter.hevyKgToSwonalLb` exactly:
 * - `weightMode === 'total'` halves the converted LB value to Swonal's canonical per-arm storage.
 * - Rounds to the 0.5 lb grid.
 * - Clamps on-Tonal weights to `[5, 200]` lb and off-Tonal weights to `[0.5, 200]` lb.
 */
export function hevyKgToSwonalLb(
  weightKg: number | null | undefined,
  weightMode: HevyWeightMode,
  isOffTonal: boolean
): number | null {
  if (weightKg == null || !Number.isFinite(weightKg) || weightKg <= 0) return null;
  const rawLb = weightKg * HEVY_KG_TO_LB;
  const adjusted = weightMode === 'total' ? rawLb / 2 : rawLb;
  const halfRounded = Math.round(adjusted * 2) / 2;
  const minLb = isOffTonal ? MIN_OFF_TONAL_WEIGHT_LB : MIN_TONAL_WEIGHT_LB;
  return Math.min(MAX_STORED_WEIGHT_LB, Math.max(minLb, halfRounded));
}

export function rawHevyLb(weightKg: number | null | undefined): number | null {
  if (weightKg == null || !Number.isFinite(weightKg) || weightKg <= 0) return null;
  return Math.round(weightKg * HEVY_KG_TO_LB * 10) / 10;
}
