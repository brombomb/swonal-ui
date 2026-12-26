import { z } from 'zod';
import { StoredAllowedPositions, toApiExercise } from './armPositions';

/**
 * Exercise fields added with the catalog's part 3 (muscleGroups, place, sides, tracking), and the
 * rules that keep them consistent with the older muscleGroup / unilateral columns. The kiosk keeps
 * the same rules (model/ExerciseFields.kt).
 *
 * Each is stored nullable: null means "no value yet" (a row written before these fields existed, or
 * by an older peer that doesn't send them). Reads return the effective value:
 * - muscleGroups: JSON text; null or "[]" means [muscleGroup]. muscleGroup stays the first entry.
 * - place: null means "tonal".
 * - sides: null means one-side when unilateral, else together. unilateral is always sides !== together.
 * - tracking: null means "reps".
 * Creates on this version store all four; an update stores what it changes, and an unset field stays
 * unset until a writer sets it (see fieldsForUpdate and exerciseCatalog.ts).
 */
export const PLACES = ['tonal', 'off-tonal'] as const;
export const SIDES = ['together', 'alternating', 'one-side'] as const;
export const TRACKING = ['reps', 'time'] as const;

export type Place = (typeof PLACES)[number];
export type Sides = (typeof SIDES)[number];
export type Tracking = (typeof TRACKING)[number];

export const DEFAULT_PLACE: Place = 'tonal';
/** At most this many muscle groups per exercise (REST, sync and the resolver below). */
export const MAX_MUSCLE_GROUPS = 12;
export const DEFAULT_TRACKING: Tracking = 'reps';

/** The stored form of the four fields (Prisma row columns). */
export interface StoredExerciseFields {
  muscleGroup: string;
  muscleGroups: string | null;
  unilateral: boolean;
  place: string | null;
  sides: string | null;
  tracking: string | null;
}

const isOneOf = <T extends string>(values: readonly T[], v: unknown): v is T =>
  typeof v === 'string' && (values as readonly string[]).includes(v);

/** Trims values, drops blanks and duplicates; the order of first appearance is kept. */
export function cleanMuscleGroups(groups: readonly unknown[]): string[] {
  const out: string[] = [];
  for (const g of groups) {
    const v = typeof g === 'string' ? g.trim() : '';
    if (v.length > 0 && !out.includes(v)) out.push(v);
  }
  return out;
}

/** REST input: blanks are dropped; a list with nothing left counts as omitted. */
export const MuscleGroupListSchema = z
  .array(z.string().max(40))
  .max(MAX_MUSCLE_GROUPS)
  .transform((list) => cleanMuscleGroups(list));

export function parseMuscleGroups(raw: string | null | undefined): string[] {
  if (!raw) return [];
  try {
    const parsed: unknown = JSON.parse(raw);
    return Array.isArray(parsed) ? cleanMuscleGroups(parsed) : [];
  } catch {
    return [];
  }
}

export function serializeMuscleGroups(groups: readonly string[]): string {
  return JSON.stringify(cleanMuscleGroups(groups));
}

export function defaultSides(unilateral: boolean): Sides {
  return unilateral ? 'one-side' : 'together';
}

/** The muscle group list a row means: the stored list, or [muscleGroup] when there is none. */
export function effectiveMuscleGroups(row: Pick<StoredExerciseFields, 'muscleGroup' | 'muscleGroups'>): string[] {
  const list = parseMuscleGroups(row.muscleGroups);
  return list.length > 0 ? list : [row.muscleGroup];
}

export function effectivePlace(row: Pick<StoredExerciseFields, 'place'>): Place {
  return isOneOf(PLACES, row.place) ? row.place : DEFAULT_PLACE;
}

export function effectiveSides(row: Pick<StoredExerciseFields, 'sides' | 'unilateral'>): Sides {
  return isOneOf(SIDES, row.sides) ? row.sides : defaultSides(row.unilateral);
}

/**
 * Whether the move is a Smart Bar move: its own accessory is the BAR and both arms pull together, and it isn't done off
 * the Tonal (that weight is the barbell's as picked up and logged, never one arm's). The kiosk and web
 * app show its weights as the bar total (twice the per-arm weight stored); stock Tonal decides it the same way. Same
 * rule as the kiosk's `model/BarWeight.kt` and the web client's `utils/barWeight.ts`.
 */
export function isBarMove(row: { accessory?: string | null } & Pick<StoredExerciseFields, 'sides' | 'unilateral' | 'place'>): boolean {
  const accessory = typeof row.accessory === 'string' ? row.accessory.trim().toUpperCase() : '';
  return accessory === 'BAR' && effectiveSides(row) === 'together' && effectivePlace(row) !== 'off-tonal';
}

export function effectiveTracking(row: Pick<StoredExerciseFields, 'tracking'>): Tracking {
  return isOneOf(TRACKING, row.tracking) ? row.tracking : DEFAULT_TRACKING;
}

/** Which of the four fields hold no value yet (an older writer left them out). */
export function unsetFields(row: StoredExerciseFields) {
  return {
    muscleGroups: parseMuscleGroups(row.muscleGroups).length === 0,
    place: !isOneOf(PLACES, row.place),
    sides: !isOneOf(SIDES, row.sides),
    tracking: !isOneOf(TRACKING, row.tracking),
  };
}

/**
 * Keeps sides and unilateral consistent on a write. `sides` wins when given. A writer that sends only
 * `unilateral` (older peers, or REST) keeps a stored sides value that still agrees with it, turns
 * together into one-side (true) or anything into together (false), and leaves an unset sides unset
 * (it follows unilateral). Returns {} when the write touches neither.
 */
export function resolveSidesWrite(
  input: { sides?: Sides | null; unilateral?: boolean },
  stored?: Pick<StoredExerciseFields, 'sides'> | null
): { sides?: Sides; unilateral?: boolean } {
  if (isOneOf(SIDES, input.sides)) {
    return { sides: input.sides, unilateral: input.sides !== 'together' };
  }
  if (input.unilateral === undefined) return {};
  const current = stored && isOneOf(SIDES, stored.sides) ? stored.sides : null;
  if (current === null) return { unilateral: input.unilateral };
  if (!input.unilateral) return { sides: 'together', unilateral: false };
  return { sides: current === 'together' ? 'one-side' : current, unilateral: true };
}

/**
 * Keeps muscleGroup = muscleGroups[0] on a write. A non-empty list sets both. A writer that sends only
 * muscleGroup (older peers) moves that group to the front of a stored list, or leaves an unset list
 * unset (it follows muscleGroup). A full list drops its last group to stay within MAX_MUSCLE_GROUPS,
 * so the result always passes sync. Returns {} when the write touches neither.
 */
export function resolveMuscleGroupsWrite(
  input: { muscleGroup?: string; muscleGroups?: readonly string[] | null },
  stored?: Pick<StoredExerciseFields, 'muscleGroups'> | null
): { muscleGroup?: string; muscleGroups?: string } {
  const list = cleanMuscleGroups(input.muscleGroups ?? []);
  if (list.length > 0) {
    return { muscleGroup: list[0], muscleGroups: serializeMuscleGroups(list) };
  }
  const group = input.muscleGroup?.trim();
  if (!group) return {};
  const storedList = stored ? parseMuscleGroups(stored.muscleGroups) : [];
  if (storedList.length === 0 || storedList[0] === group) return { muscleGroup: group };
  return {
    muscleGroup: group,
    muscleGroups: serializeMuscleGroups([group, ...storedList.filter((g) => g !== group)].slice(0, MAX_MUSCLE_GROUPS)),
  };
}

/** All four fields as this version stores them on a create (explicit values, never unset). */
export function explicitFieldsForCreate(input: {
  muscleGroup: string;
  muscleGroups?: readonly string[] | null;
  unilateral: boolean;
  place?: Place | null;
  sides?: Sides | null;
  tracking?: Tracking | null;
}) {
  const groups = resolveMuscleGroupsWrite(input);
  const muscleGroup = groups.muscleGroup ?? input.muscleGroup;
  const sides = isOneOf(SIDES, input.sides) ? input.sides : defaultSides(input.unilateral);
  return {
    muscleGroup,
    muscleGroups: groups.muscleGroups ?? serializeMuscleGroups([muscleGroup]),
    place: input.place ?? DEFAULT_PLACE,
    sides,
    unilateral: sides !== 'together',
    tracking: input.tracking ?? DEFAULT_TRACKING,
  };
}

/**
 * An update on this version: the given fields, plus what they imply for muscleGroup / unilateral (and a
 * stored list or sides moved along with them). A field the request leaves out keeps its stored value,
 * also when that is unset: an unset field may have been dropped by an older peer while another engine
 * still holds its value, and storing the default here would send it there with this edit's newer stamp.
 */
export function fieldsForUpdate(
  input: {
    muscleGroup?: string;
    muscleGroups?: readonly string[] | null;
    unilateral?: boolean;
    place?: Place | null;
    sides?: Sides | null;
    tracking?: Tracking | null;
  },
  stored: StoredExerciseFields
) {
  return {
    ...resolveMuscleGroupsWrite(input, stored),
    ...resolveSidesWrite(input, stored),
    ...(input.place ? { place: input.place } : {}),
    ...(input.tracking ? { tracking: input.tracking } : {}),
  };
}

/** Prisma row -> API JSON: allowed* and muscleGroups as arrays, effective place/sides/tracking. */
export function toApiExerciseRow<T extends StoredAllowedPositions & StoredExerciseFields & {
  mediaUrl: string | null; videoPackMediaUrl?: string | null;
}>(row: T) {
  const { videoPackMediaUrl, ...api } = toApiExercise(row);
  return {
    ...api,
    mediaUrl: videoPackMediaUrl ?? row.mediaUrl,
    muscleGroups: effectiveMuscleGroups(row),
    place: effectivePlace(row),
    sides: effectiveSides(row),
    tracking: effectiveTracking(row),
  };
}
