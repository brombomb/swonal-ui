import type { Exercise } from '../types';

export type MuscleRegionState =
  | 'neutral'
  | 'fatigue-low'
  | 'fatigue-mid'
  | 'fatigue-high'
  | 'secondary'
  | 'primary';

export interface ExerciseFocus {
  primary: Set<string>;
  secondary: Set<string>;
}

export interface MuscleFatigueEntry {
  group: string;
  recentExposure: number;
}

export const HIGH_EXPOSURE_THRESHOLD = 3.0;
export const MID_EXPOSURE_THRESHOLD = 1.0;

export const CANONICAL_MUSCLES: readonly string[] = [
  'Front delts',
  'Side delts',
  'Pecs',
  'Biceps',
  'Forearms',
  'Abs',
  'Obliques',
  'Hip abductors',
  'Quads',
  'Adductors',
  'Rear delts',
  'Rotator cuff',
  'Upper traps',
  'Mid back',
  'Lats',
  'Spinal erectors',
  'Triceps',
  'Glutes',
  'Hamstrings',
  'Calves',
];

const CANONICAL_BY_LOWER = new Map<string, string>(
  CANONICAL_MUSCLES.map((name) => [name.toLowerCase(), name])
);

const GROUP_ALIASES = new Map<string, readonly string[]>([
  ['chest', ['Pecs']],
  ['pectorals', ['Pecs']],
  ['pecs', ['Pecs']],
  ['back', ['Lats', 'Mid back', 'Upper traps']],
  ['upper back', ['Mid back', 'Upper traps']],
  ['lower back', ['Spinal erectors']],
  ['shoulders', ['Front delts', 'Side delts', 'Rear delts']],
  ['delts', ['Front delts', 'Side delts', 'Rear delts']],
  ['deltoids', ['Front delts', 'Side delts', 'Rear delts']],
  ['arms', ['Biceps', 'Triceps', 'Forearms']],
  ['core', ['Abs', 'Obliques']],
  ['abdominals', ['Abs', 'Obliques']],
  ['legs', ['Quads', 'Glutes', 'Hamstrings', 'Calves']],
  ['lower body', ['Quads', 'Glutes', 'Hamstrings', 'Calves']],
  ['legs / posterior', ['Glutes', 'Hamstrings', 'Calves']],
  ['posterior chain', ['Glutes', 'Hamstrings', 'Calves']],
  ['traps', ['Upper traps']],
  ['trapezius', ['Upper traps']],
  ['quadriceps', ['Quads']],
  ['gluteals', ['Glutes']],
  ['full body', ['Pecs', 'Lats', 'Quads', 'Glutes', 'Abs', 'Front delts']],
]);

/**
 * Maps any canonical anatomical name or broad group label (case-insensitive) to one or more
 * canonical anatomical muscle names. Unknown or blank labels return an empty array.
 */
export function normalizeMuscleGroup(raw: string | null | undefined): string[] {
  const cleaned = raw?.trim().toLowerCase();
  if (!cleaned) return [];
  const canonical = CANONICAL_BY_LOWER.get(cleaned);
  if (canonical) return [canonical];
  const alias = GROUP_ALIASES.get(cleaned);
  return alias ? [...alias] : [];
}

/**
 * Extracts normalized primary and secondary anatomical muscles for an exercise.
 * Prefers `exercise.muscleProfile` when present; otherwise falls back to `muscleGroups` / `muscleGroup`.
 * Any muscle in `primary` is excluded from `secondary`.
 */
export function resolveExerciseFocus(
  exercise: Pick<Exercise, 'muscleGroup' | 'muscleGroups' | 'muscleProfile'> | null | undefined
): ExerciseFocus {
  const primary = new Set<string>();
  const secondary = new Set<string>();
  if (!exercise) return { primary, secondary };

  const profile = exercise.muscleProfile;
  if (profile && (profile.primary.length > 0 || profile.secondary.length > 0)) {
    for (const g of profile.primary) {
      for (const m of normalizeMuscleGroup(g)) primary.add(m);
    }
    for (const g of profile.secondary) {
      for (const m of normalizeMuscleGroup(g)) secondary.add(m);
    }
  } else {
    const rawGroups = (exercise.muscleGroups && exercise.muscleGroups.length > 0
      ? exercise.muscleGroups
      : [exercise.muscleGroup]
    )
      .map((g) => (typeof g === 'string' ? g.trim() : ''))
      .filter((g) => g.length > 0);
    const deduped = Array.from(new Set(rawGroups));
    if (deduped.length > 0) {
      for (const m of normalizeMuscleGroup(deduped[0])) primary.add(m);
      for (let i = 1; i < deduped.length; i++) {
        for (const m of normalizeMuscleGroup(deduped[i])) secondary.add(m);
      }
    }
  }

  for (const m of primary) {
    secondary.delete(m);
  }
  return { primary, secondary };
}

/**
 * Maps recent 72h readiness exposure into canonical anatomical muscle names, taking the highest
 * exposure when multiple broad/specific entries map to the same anatomical region.
 */
export function normalizeFatigueExposure(
  muscles: readonly MuscleFatigueEntry[] | null | undefined
): Map<string, number> {
  const out = new Map<string, number>();
  if (!muscles || muscles.length === 0) return out;
  for (const entry of muscles) {
    if (!Number.isFinite(entry.recentExposure) || entry.recentExposure <= 0) continue;
    for (const canonical of normalizeMuscleGroup(entry.group)) {
      const prev = out.get(canonical);
      if (prev === undefined || entry.recentExposure > prev) {
        out.set(canonical, entry.recentExposure);
      }
    }
  }
  return out;
}

/**
 * Resolves the visual state for every canonical muscle.
 * Precedence: primary > secondary > fatigue-high > fatigue-mid > fatigue-low > neutral.
 */
export function resolveMuscleRegionStates(
  exercise: Pick<Exercise, 'muscleGroup' | 'muscleGroups' | 'muscleProfile'> | null | undefined,
  muscles: readonly MuscleFatigueEntry[] | null | undefined
): Map<string, MuscleRegionState> {
  const focus = resolveExerciseFocus(exercise);
  const fatigue = normalizeFatigueExposure(muscles);
  const states = new Map<string, MuscleRegionState>();
  for (const muscle of CANONICAL_MUSCLES) {
    const exposure = fatigue.get(muscle) ?? 0;
    let state: MuscleRegionState = 'neutral';
    if (focus.primary.has(muscle)) {
      state = 'primary';
    } else if (focus.secondary.has(muscle)) {
      state = 'secondary';
    } else if (exposure >= HIGH_EXPOSURE_THRESHOLD) {
      state = 'fatigue-high';
    } else if (exposure >= MID_EXPOSURE_THRESHOLD) {
      state = 'fatigue-mid';
    } else if (exposure > 0) {
      state = 'fatigue-low';
    }
    states.set(muscle, state);
  }
  return states;
}

export function describeMuscleFocus(
  exercise: Pick<Exercise, 'muscleGroup' | 'muscleGroups' | 'muscleProfile'> | null | undefined,
  muscles: readonly MuscleFatigueEntry[] | null | undefined
): string {
  const focus = resolveExerciseFocus(exercise);
  const fatigue = normalizeFatigueExposure(muscles);
  const parts: string[] = [];
  if (focus.primary.size > 0) {
    parts.push(`Primary: ${Array.from(focus.primary).join(', ')}`);
  }
  if (focus.secondary.size > 0) {
    parts.push(`Secondary: ${Array.from(focus.secondary).join(', ')}`);
  }
  const fatiguedNames = Array.from(fatigue.entries())
    .filter(([, exp]) => exp >= MID_EXPOSURE_THRESHOLD)
    .sort((a, b) => b[1] - a[1])
    .slice(0, 3)
    .map(([name]) => name);
  if (fatiguedNames.length > 0) {
    parts.push(`Fatigued: ${fatiguedNames.join(', ')}`);
  }
  return parts.length === 0 ? 'Muscle focus map' : `Muscle focus map. ${parts.join('. ')}`;
}
