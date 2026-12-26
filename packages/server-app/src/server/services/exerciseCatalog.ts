// Built-in exercises shared with the Android kiosk: packages/catalog/exercises.json (see its README),
// plus legacy-seed.json, the values older seeds wrote (to find and update rows older installs made).
// esbuild inlines both JSON files into dist/server, so the built server needs no catalog file at
// runtime; `tsx prisma/seed.ts` and the tests read them from the repo. The Docker image gets them as
// the named build context "catalog" (docker-compose.yml), which lands at /catalog.
import crypto from 'crypto';
import { Exercise as ExerciseRow, Prisma, PrismaClient } from '@prisma/client';
import catalogFile from '../../../../catalog/exercises.json';
import legacyFile from '../../../../catalog/legacy-seed.json';
import programRules from '../../../../catalog/program-import.json';
import { ARM_POSITION_RANGES, parsePositionSet, serializePositionSet } from '../utils/armPositions';
import {
  effectiveMuscleGroups,
  effectivePlace,
  effectiveSides,
  effectiveTracking,
  Place,
  PLACES,
  serializeMuscleGroups,
  Sides,
  SIDES,
  Tracking,
  TRACKING,
  unsetFields,
} from '../utils/exerciseFields';

export interface CatalogExercise {
  /** uuidv5(SWONAL_CATALOG_NAMESPACE, key); never changes. */
  id: string;
  /** Stable slug, e.g. "bench-press"; never reused or changed. */
  key: string;
  /** Content revision: bump it when the entry changes, so installs apply the new values. */
  rev: number;
  name: string;
  /** muscleGroups[0]; kept for older peers. */
  muscleGroup: string;
  /** Every muscle group the move works, main one first. */
  muscleGroups: string[];
  /** Readiness metadata keyed to the exercise, independent of exercise-row reconciliation. */
  muscleProfile?: { primary: string[]; secondary: string[] };
  accessory: string;
  recommendedHeight: number;
  recommendedRotation: number;
  recommendedAngle: number;
  /** Acceptable positions; empty = only the recommended value counts. */
  allowedHeights: number[];
  allowedRotations: number[];
  allowedAngles: number[];
  /** sides !== 'together'; kept for older peers. */
  unilateral: boolean;
  /** together, alternating (one side, then the other, rep by rep) or one-side (all reps per side). */
  sides: Sides;
  /** tonal, or off-tonal (done away from the machine, e.g. Push-Up). */
  place: Place;
  /** reps or time. */
  tracking: Tracking;
  notes: string;
  mediaUrl: string;
}

/** The exercise columns an older swonal seed wrote (legacy-seed.json). */
export interface LegacyValues {
  name: string;
  muscleGroup: string;
  accessory: string;
  recommendedHeight: number;
  recommendedRotation: number;
  recommendedAngle: number;
  allowedHeights: number[];
  allowedRotations: number[];
  allowedAngles: number[];
  unilateral: boolean;
  notes: string | null;
  mediaUrl: string | null;
}

export interface LegacyEntry {
  key: string;
  /** Ids older installs used for this move (the kiosk's old fixed ids). */
  ids: string[];
  values: LegacyValues[];
}

/** Namespace for built-in exercise ids: id = uuidv5(SWONAL_CATALOG_NAMESPACE, key). */
export const SWONAL_CATALOG_NAMESPACE = 'c0a421c4-d8b1-4b97-865f-0030209e4b18';

export const CATALOG_EXERCISES: readonly CatalogExercise[] = catalogFile.exercises as CatalogExercise[];
const programOnlyKeys = new Set(programRules.programKeys);
export const CORE_CATALOG_EXERCISES = CATALOG_EXERCISES.filter(entry => !programOnlyKeys.has(entry.key));
export const LEGACY_SEED: readonly LegacyEntry[] = legacyFile.entries;

export const CATALOG_KEY_PATTERN = /^[a-z0-9]+(-[a-z0-9]+)*$/;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

const AXES = [
  ['height', 'recommendedHeight', 'allowedHeights'],
  ['rotation', 'recommendedRotation', 'allowedRotations'],
  ['angle', 'recommendedAngle', 'allowedAngles'],
] as const;

/**
 * Problems that stop the reconcile from writing anything (empty = valid). The kiosk runs the same
 * checks. Allowed sets must already be in the stored form (sorted, no duplicates, holding the
 * recommended value), so both engines store an entry exactly as written.
 */
export function validateCatalog(
  entries: readonly CatalogExercise[],
  legacy: readonly LegacyEntry[] = []
): string[] {
  const errors: string[] = [];
  const seen = { id: new Set<string>(), key: new Set<string>(), name: new Set<string>() };
  for (const e of entries) {
    const at = `exercise ${e.key}`;
    for (const field of ['id', 'key', 'name'] as const) {
      if (seen[field].has(e[field])) errors.push(`${at}: duplicate ${field} ${e[field]}`);
      seen[field].add(e[field]);
    }
    if (!UUID_PATTERN.test(e.id)) errors.push(`${at}: id ${e.id} is not a lowercase UUID`);
    if (!CATALOG_KEY_PATTERN.test(e.key)) errors.push(`${at}: key is not a slug`);
    if (!Number.isInteger(e.rev) || e.rev < 1) errors.push(`${at}: rev ${e.rev} is not an integer >= 1`);
    if (e.name.trim() === '') errors.push(`${at}: name is blank`);
    if (e.muscleGroup.trim() === '') errors.push(`${at}: muscleGroup is blank`);
    const groups = Array.isArray(e.muscleGroups) ? e.muscleGroups : [];
    if (groups.length === 0) errors.push(`${at}: muscleGroups is empty`);
    if (groups.some((g) => typeof g !== 'string' || g.trim() === '')) errors.push(`${at}: muscleGroups has a blank value`);
    // Stored trimmed (serializeMuscleGroups), so an untrimmed value would hash differently from its row.
    else if (groups.some((g) => g !== g.trim())) errors.push(`${at}: muscleGroups has a value with spaces around it`);
    if (new Set(groups).size !== groups.length) errors.push(`${at}: muscleGroups has a duplicate`);
    if (groups.length > 0 && groups[0] !== e.muscleGroup) errors.push(`${at}: muscleGroup must be muscleGroups[0]`);
    if (!(PLACES as readonly string[]).includes(e.place)) errors.push(`${at}: place ${e.place} is not one of ${PLACES.join(', ')}`);
    if (!(SIDES as readonly string[]).includes(e.sides)) errors.push(`${at}: sides ${e.sides} is not one of ${SIDES.join(', ')}`);
    else if (e.unilateral !== (e.sides !== 'together')) errors.push(`${at}: unilateral must be (sides != together)`);
    if (!(TRACKING as readonly string[]).includes(e.tracking)) {
      errors.push(`${at}: tracking ${e.tracking} is not one of ${TRACKING.join(', ')}`);
    }
    for (const [axis, recommended, allowed] of AXES) {
      const { min, max } = ARM_POSITION_RANGES[axis];
      const rec = e[recommended];
      const set = e[allowed];
      if (!Number.isInteger(rec) || rec < min || rec > max) errors.push(`${at}: ${recommended} ${rec} not in ${min}-${max}`);
      if (set.some((v) => !Number.isInteger(v) || v < min || v > max)) errors.push(`${at}: ${allowed} out of ${min}-${max}`);
      if (set.some((v, i) => i > 0 && v <= set[i - 1])) errors.push(`${at}: ${allowed} must be sorted, without duplicates`);
      if (set.length > 0 && !set.includes(rec)) errors.push(`${at}: ${allowed} must include ${recommended} ${rec}`);
    }
  }
  const legacyIds = new Set<string>();
  for (const l of legacy) {
    if (!seen.key.has(l.key)) errors.push(`legacy entry ${l.key}: key is not in the catalog`);
    for (const id of l.ids) {
      if (seen.id.has(id) || legacyIds.has(id)) errors.push(`legacy entry ${l.key}: id ${id} is used twice`);
      legacyIds.add(id);
    }
  }
  return errors;
}

/** The exercise columns the catalog manages (everything in managedHash), allowed sets sorted. */
export interface ManagedExerciseFields {
  name: string;
  /** The effective list (a row with none means [muscleGroup]). */
  muscleGroups: string[];
  muscleGroup: string;
  accessory: string;
  recommendedHeight: number;
  recommendedRotation: number;
  recommendedAngle: number;
  allowedHeights: number[];
  allowedRotations: number[];
  allowedAngles: number[];
  unilateral: boolean;
  /** Effective values (a row with none uses the default). */
  sides: Sides;
  place: Place;
  tracking: Tracking;
  notes: string | null;
}

const sorted = (values: readonly number[]) => [...values].sort((a, b) => a - b);

export function managedFieldsFromEntry(e: CatalogExercise): ManagedExerciseFields {
  return {
    name: e.name,
    muscleGroups: [...e.muscleGroups],
    muscleGroup: e.muscleGroup,
    accessory: e.accessory,
    recommendedHeight: e.recommendedHeight,
    recommendedRotation: e.recommendedRotation,
    recommendedAngle: e.recommendedAngle,
    allowedHeights: sorted(e.allowedHeights),
    allowedRotations: sorted(e.allowedRotations),
    allowedAngles: sorted(e.allowedAngles),
    unilateral: e.unilateral,
    sides: e.sides,
    place: e.place,
    tracking: e.tracking,
    notes: e.notes,
  };
}

export function managedFieldsFromRow(row: ExerciseRow): ManagedExerciseFields {
  return {
    name: row.name,
    muscleGroups: effectiveMuscleGroups(row),
    muscleGroup: row.muscleGroup,
    accessory: row.accessory,
    recommendedHeight: row.recommendedHeight,
    recommendedRotation: row.recommendedRotation,
    recommendedAngle: row.recommendedAngle,
    allowedHeights: parsePositionSet(row.allowedHeights),
    allowedRotations: parsePositionSet(row.allowedRotations),
    allowedAngles: parsePositionSet(row.allowedAngles),
    unilateral: row.unilateral,
    sides: effectiveSides(row),
    place: effectivePlace(row),
    tracking: effectiveTracking(row),
    notes: row.notes,
  };
}

const sha256OfJson = (payload: unknown[]) =>
  crypto.createHash('sha256').update(JSON.stringify(payload)).digest('hex');

/**
 * SHA-256 hex of the UTF-8 bytes of the compact JSON array (JSON.stringify, no whitespace,
 * non-ASCII not escaped) of the managed fields. Byte-identical with the kiosk, and synced as
 * catalogHash: "the content the catalog last wrote to this row". mediaUrl is not managed (a custom
 * demo URL never blocks a catalog fix).
 */
export function managedHash(f: ManagedExerciseFields): string {
  return sha256OfJson([
    f.name,
    f.muscleGroups,
    f.muscleGroup,
    f.accessory,
    f.recommendedHeight,
    f.recommendedRotation,
    f.recommendedAngle,
    sorted(f.allowedHeights),
    sorted(f.allowedRotations),
    sorted(f.allowedAngles),
    f.unilateral,
    f.sides,
    f.place,
    f.tracking,
    f.notes ?? '',
  ]);
}

/**
 * The hash the previous version (before muscleGroups, sides, place and tracking) wrote. A row whose
 * catalogHash is this, and that has none of the newer fields yet, is still untouched.
 */
export function part2Hash(f: ManagedExerciseFields): string {
  return sha256OfJson([
    f.name,
    f.muscleGroup,
    f.accessory,
    f.recommendedHeight,
    f.recommendedRotation,
    f.recommendedAngle,
    sorted(f.allowedHeights),
    sorted(f.allowedRotations),
    sorted(f.allowedAngles),
    f.unilateral,
    f.notes ?? '',
  ]);
}

/**
 * True when a row still holds what the catalog last wrote to it: its catalogHash, or, for a row with
 * none of the newer fields set yet, the previous version's hash of its values (an install upgraded
 * from that version).
 */
function holdsCatalogContent(row: ExerciseRow, rowFields: ManagedExerciseFields): boolean {
  if (row.catalogHash === null) return false;
  if (managedHash(rowFields) === row.catalogHash) return true;
  const unset = unsetFields(row);
  return unset.muscleGroups && unset.place && unset.sides && unset.tracking && part2Hash(rowFields) === row.catalogHash;
}

/**
 * For a row whose newer fields are partly or wholly unset: the row's values with the ones those fields
 * held, when the row's catalogHash proves them (an older peer synced the catalog's content and hash but
 * dropped the fields it doesn't know). Null otherwise. Each unset field is tried with the entry's value
 * first, then every other value it can take (the muscle group list: the entry's, or [muscleGroup]), so a
 * revision that changes a field away from the value the hash was made with is still recognised. Only
 * used to judge the row: these values are never stored (see keepDroppedFieldsUnset).
 */
function droppedFieldsFill(row: ExerciseRow, rowFields: ManagedExerciseFields, target: ManagedExerciseFields) {
  if (row.catalogHash === null || managedHash(rowFields) === row.catalogHash) return null;
  const unset = unsetFields(row);
  if (!unset.muscleGroups && !unset.place && !unset.sides && !unset.tracking) return null;
  const options = <T>(isUnset: boolean, current: T, preferred: T, all: readonly T[]): T[] =>
    isUnset ? [...new Set([preferred, ...all])] : [current];
  const groupOptions = unset.muscleGroups ? [target.muscleGroups, [rowFields.muscleGroup]] : [rowFields.muscleGroups];
  for (const muscleGroups of groupOptions) {
    for (const place of options(unset.place, rowFields.place, target.place, PLACES)) {
      for (const sides of options(unset.sides, rowFields.sides, target.sides, SIDES)) {
        for (const tracking of options(unset.tracking, rowFields.tracking, target.tracking, TRACKING)) {
          const filled: ManagedExerciseFields = { ...rowFields, muscleGroups, place, sides, tracking };
          if (managedHash(filled) === row.catalogHash) return filled;
        }
      }
    }
  }
  return null;
}

/**
 * The content write for an untouched row, minus the newer fields an older peer dropped that the catalog
 * isn't changing. A row the current hash formula vouches for, with one of these fields unset, lost it on
 * the way through an older peer (a newer engine wrote that hash; creates on this version store all four,
 * and no write clears one). The value the row was judged with (the entry's, or the default) is a guess, and a stamped
 * write would send it to every engine, including a newer one that still holds an owner's change to it.
 * Left unset, sync sends null and the receiver keeps its own value. A field the catalog does change is
 * written: that is the catalog's own update of a row it judged untouched.
 */
function keepDroppedFieldsUnset(
  content: ReturnType<typeof contentData>,
  row: ExerciseRow,
  rowFields: ManagedExerciseFields,
  target: ManagedExerciseFields
) {
  if (row.catalogHash === null || managedHash(rowFields) !== row.catalogHash) return content;
  const unset = unsetFields(row);
  const { muscleGroups, place, sides, tracking, ...rest } = content;
  const keep = (field: 'place' | 'sides' | 'tracking') => unset[field] && rowFields[field] === target[field];
  const keepGroups =
    unset.muscleGroups &&
    rowFields.muscleGroups.length === target.muscleGroups.length &&
    rowFields.muscleGroups.every((g, i) => g === target.muscleGroups[i]);
  return {
    ...rest,
    ...(keepGroups ? {} : { muscleGroups }),
    ...(keep('place') ? {} : { place }),
    ...(keep('sides') ? {} : { sides }),
    ...(keep('tracking') ? {} : { tracking }),
  };
}

/** The newer fields at their defaults (an older seed never wrote anything else). */
function newerFieldsAtDefaults(f: ManagedExerciseFields): boolean {
  return (
    f.muscleGroups.length === 1 &&
    f.muscleGroups[0] === f.muscleGroup &&
    f.place === 'tonal' &&
    f.sides === (f.unilateral ? 'one-side' : 'together') &&
    f.tracking === 'reps'
  );
}

const sameList = (a: readonly number[], b: readonly number[]) => {
  const x = sorted(a);
  const y = sorted(b);
  return x.length === y.length && x.every((v, i) => v === y[i]);
};

/** Blank or whitespace-only media counts as none. */
const mediaOrEmpty = (url: string | null | undefined) => (url && url.trim() !== '' ? url : '');

/** The old columns other than name and mediaUrl equal (allowed sets as sorted lists, null notes = ""). */
function sameContent(row: ExerciseRow, v: Omit<LegacyValues, 'name' | 'mediaUrl'>): boolean {
  return (
    v.muscleGroup === row.muscleGroup &&
    v.accessory === row.accessory &&
    v.recommendedHeight === row.recommendedHeight &&
    v.recommendedRotation === row.recommendedRotation &&
    v.recommendedAngle === row.recommendedAngle &&
    sameList(v.allowedHeights, parsePositionSet(row.allowedHeights)) &&
    sameList(v.allowedRotations, parsePositionSet(row.allowedRotations)) &&
    sameList(v.allowedAngles, parsePositionSet(row.allowedAngles)) &&
    v.unilateral === row.unilateral &&
    (v.notes ?? '') === (row.notes ?? '')
  );
}

/** Still one of an older seed's values (mediaUrl not compared: a custom demo URL isn't an edit). */
export function rowMatchesLegacy(row: ExerciseRow, values: readonly LegacyValues[]): boolean {
  return values.some((v) => v.name === row.name && sameContent(row, v));
}

/** A built-in its owner renamed: every old column but the name equal, mediaUrl included. */
function fingerprintMatches(row: ExerciseRow, v: LegacyValues): boolean {
  return sameContent(row, v) && mediaOrEmpty(v.mediaUrl) === mediaOrEmpty(row.mediaUrl);
}

function contentData(t: ManagedExerciseFields) {
  return {
    name: t.name,
    muscleGroup: t.muscleGroup,
    accessory: t.accessory,
    recommendedHeight: t.recommendedHeight,
    recommendedRotation: t.recommendedRotation,
    recommendedAngle: t.recommendedAngle,
    allowedHeights: serializePositionSet(t.allowedHeights),
    allowedRotations: serializePositionSet(t.allowedRotations),
    allowedAngles: serializePositionSet(t.allowedAngles),
    unilateral: t.unilateral,
    muscleGroups: serializeMuscleGroups(t.muscleGroups),
    place: t.place,
    sides: t.sides,
    tracking: t.tracking,
    notes: t.notes,
  };
}

/** The kiosk's seed timestamp: any real edit on either engine wins sync against an inserted row. */
export const CATALOG_INSERT_UPDATED_AT_MS = 1;

export interface ReconcileResult {
  inserted: number;
  /** Untouched rows moved to the catalog's current values (or their empty media filled). */
  updated: number;
  /** Rows whose only change was catalogKey / catalogRev / catalogHash. */
  linked: number;
  /** Rows left alone because they already hold a newer catalog rev than this file. */
  newer: number;
  /** One message per catalog entry that could not be applied. */
  skipped: string[];
  /** Catalog problems; when non-empty nothing was written. */
  errors: string[];
}

export interface ReconcileOptions {
  insertOnly?: boolean;
  animation?: (key: string, protectedUrl?: string) => string | undefined;
  /** Abort the movement transaction if the staged library cannot be published. */
  beforeWrite?: (tx: Prisma.TransactionClient) => Promise<void>;
  beforeCommit?: (tx: Prisma.TransactionClient) => void | Promise<void>;
  entries?: readonly CatalogExercise[];
  legacy?: readonly LegacyEntry[];
  now?: Date;
  log?: Pick<Console, 'log' | 'warn'>;
}

/**
 * Applies the catalog to the exercise table, on every start (packages/catalog/README.md has the
 * rules; the kiosk implements the same ones). Idempotent: a second run writes nothing. One
 * transaction; never deletes, undeletes or changes the primary key of a row.
 *
 * Content writes keep last-writer-wins stamps (inserts epoch + 1 ms, updates the row's updatedAt
 * + 1 ms), so a real edit made later on either engine still wins sync, and set catalogAppliedAt so
 * paired kiosks still get them in their next delta pull.
 */
export async function reconcileExerciseCatalog(
  client: PrismaClient,
  options: ReconcileOptions = {}
): Promise<ReconcileResult> {
  const entries = options.entries ?? CATALOG_EXERCISES;
  const legacy = options.legacy ?? LEGACY_SEED;
  const log = options.log ?? console;
  const now = options.now ?? new Date();
  const result: ReconcileResult = { inserted: 0, updated: 0, linked: 0, newer: 0, skipped: [], errors: [] };

  result.errors = validateCatalog(entries, legacy);
  if (result.errors.length > 0) {
    log.warn(`[catalog] not applied, ${result.errors.length} problem(s): ${result.errors.join('; ')}`);
    return result;
  }

  const legacyByKey = new Map(legacy.map((l) => [l.key, l]));
  // Demo paths that came with swonal; a row holding one of these (or none) follows the catalog.
  const builtInMedia = new Set<string>([
    ...entries.map((e) => e.mediaUrl),
    ...legacy.flatMap((l) => l.values.map((v) => v.mediaUrl ?? '')),
  ]);
  const followsCatalogMedia = (url: string | null) => mediaOrEmpty(url) === '' || builtInMedia.has(url!);
  // Ids that belong to some entry (catalog ids and the old kiosk ids).
  const ownerOfId = new Map<string, string>();
  for (const e of entries) ownerOfId.set(e.id, e.key);
  for (const l of legacy) for (const id of l.ids) ownerOfId.set(id, l.key);
  const skip = (msg: string) => {
    result.skipped.push(msg);
    log.warn(`[catalog] skipped ${msg}`);
  };

  await client.$transaction(
    async (tx) => {
      await options.beforeWrite?.(tx);
      const rows = await tx.exercise.findMany();
      const byId = new Map(rows.map((r) => [r.id, r]));
      const byName = new Map(rows.map((r) => [r.name, r]));
      // Several rows can carry a key (e.g. a renamed copy): prefer a live one, then the newest.
      const byKey = (key: string): ExerciseRow | undefined =>
        rows
          .filter((r) => r.catalogKey === key)
          .sort(
            (a, b) =>
              Number(a.deletedAt !== null) - Number(b.deletedAt !== null) ||
              b.updatedAt.getTime() - a.updatedAt.getTime()
          )[0];
      const stamp = (row: ExerciseRow) => ({
        updatedAt: new Date(row.updatedAt.getTime() + 1),
        catalogAppliedAt: now,
      });
      // Passing updatedAt explicitly also keeps Prisma's @updatedAt from moving it.
      const write = async (row: ExerciseRow, data: Prisma.ExerciseUpdateInput & { updatedAt: Date }) => {
        const updated = await tx.exercise.update({ where: { id: row.id }, data });
        if (updated.name !== row.name) {
          byName.delete(row.name);
          byName.set(updated.name, row);
        }
        Object.assign(row, updated);
      };

      // Inserts and renames whose name another row holds: { the row being renamed (none for an insert) }.
      const blocked: {
        key: string;
        row?: ExerciseRow;
        name: string;
        apply: () => Promise<void>;
        /** The skip message when the name is still held at the end (default: a collision). */
        heldBy?: (holderId: string) => string;
      }[] = [];
      // Rows whose (key-linking) rename is set aside: already that entry's for the lookups below.
      const pendingKey = new Map<string, string>();
      for (const entry of entries) {
        // Match only the bundled category diagram for this key, never a custom SVG.
        const canUseDemo = (url: string | null) => !url?.trim() ||
          (url === entry.mediaUrl && url.startsWith('/media/') && url.endsWith('.svg'));
        const target = managedFieldsFromEntry(entry);
        const targetHash = managedHash(target);
        const old = legacyByKey.get(entry.key);
        const legacyValues = old?.values ?? [];
        const isOriginalSeed = old !== undefined;
        const bookkeeping = { catalogKey: entry.key, catalogRev: entry.rev, catalogHash: targetHash };
        const insert = async () => {
          const created = await tx.exercise.create({
            data: {
              id: entry.id,
              ...contentData(target),
              mediaUrl: options.insertOnly && canUseDemo(entry.mediaUrl)
                ? (options.animation?.(entry.key) ?? entry.mediaUrl) : entry.mediaUrl,
              ...bookkeeping,
              updatedAt: new Date(CATALOG_INSERT_UPDATED_AT_MS),
              catalogAppliedAt: now,
            },
          });
          rows.push(created);
          byId.set(created.id, created);
          byName.set(created.name, created);
          result.inserted += 1;
        };

        if (options.insertOnly) {
          let existing = byKey(entry.key);
          // Older sync stripped keys longer than 120 characters. Only repair an exact
          // deterministic match. Never adopt a name collision or revive a tombstone.
          const stripped = byId.get(entry.id);
          if (!existing && entry.key.length > 120 && stripped && !stripped.deletedAt &&
              stripped.catalogKey === null && stripped.name === entry.name && stripped.accessory === entry.accessory) {
            await write(stripped, { catalogKey: entry.key, ...stamp(stripped) });
            result.linked++;
            existing = stripped;
          }
          if (!existing) {
            if (!byId.has(entry.id) && !rows.some((row) => row.name.toLowerCase() === entry.name.toLowerCase())) await insert();
          } else if (!existing.deletedAt) {
            const protectedUrl = canUseDemo(existing.mediaUrl) ? undefined : existing.mediaUrl ?? undefined;
            const mediaUrl = options.animation?.(entry.key, protectedUrl);
            if (mediaUrl && mediaUrl !== existing.mediaUrl) await write(existing, { mediaUrl, ...stamp(existing) });
          }
          continue;
        }

        // 1. Find the row: id -> old kiosk id -> catalog key -> name -> legacy names -> fingerprint.
        let row: ExerciseRow | undefined =
          byId.get(entry.id) ??
          (old?.ids ?? []).map((id) => byId.get(id)).find((r) => r !== undefined) ??
          byKey(entry.key);
        let renamed = false;
        if (!row) {
          // A row keyed to another entry, or sitting under another entry's id, is that entry's (the
          // owner renamed it to this name): skip it here, so this entry's own row is still looked for.
          // Old seed names first: a key-less row with only the current name may be another move's (a
          // catalog rename onto its old name) or the user's own.
          const named = [...legacyValues.map((v) => v.name), entry.name]
            .map((n) => byName.get(n))
            .find(
              (r) =>
                r !== undefined &&
                (r.catalogKey ?? pendingKey.get(r.id) ?? ownerOfId.get(r.id) ?? entry.key) === entry.key
            );
          if (named && named.catalogKey === null && !isOriginalSeed) {
            // Only the original seed adopts rows by name: for a newer move, a key-less row with its
            // name is the user's own exercise, never adopted. It may still be an original move's row
            // that a later entry renames away, so the insert waits for the other entries.
            const held = named.name;
            blocked.push({
              key: entry.key,
              name: held,
              apply: insert,
              heldBy: (id) => `the name "${held}" belongs to a user exercise (${id})`,
            });
            continue;
          }
          row = named;
        }
        if (!row && isOriginalSeed) {
          // Only the original seed adopts a renamed row by its values, as with names: a newer move has
          // no old values, and a key-less row that happens to hold its values is the user's own.
          const prints: LegacyValues[] = [...legacyValues, { ...target, mediaUrl: entry.mediaUrl }];
          const matches = rows.filter(
            (r) =>
              r.catalogKey === null &&
              !pendingKey.has(r.id) &&
              (ownerOfId.get(r.id) ?? entry.key) === entry.key && // not another entry's row
              prints.some((p) => fingerprintMatches(r, p))
          );
          // A live copy first; a deleted one (renamed, then deleted) is linked and stays deleted.
          const live = matches.filter((r) => r.deletedAt === null);
          const candidates = live.length > 0 ? live : matches;
          if (candidates.length > 1) {
            skip(`${entry.key}: ${candidates.length} renamed rows match its values (${candidates.map((m) => m.id).join(', ')})`);
            continue;
          }
          row = candidates[0];
          renamed = row !== undefined;
        }
        if (row && row.catalogKey !== null && row.catalogKey !== entry.key) {
          skip(`${entry.key}: matched row ${row.id} already belongs to ${row.catalogKey}`);
          continue;
        }

        // 2. Missing -> insert.
        if (!row) {
          if (byId.has(entry.id)) {
            skip(`${entry.key}: id already taken`);
            continue;
          }
          if (byName.has(entry.name)) {
            // Maybe another built-in that a later entry renames away: retried after the loop.
            blocked.push({ key: entry.key, name: entry.name, apply: insert });
            continue;
          }
          await insert();
          continue;
        }

        // Never downgrade: the row already follows a newer catalog than this file.
        if (row.catalogRev !== null && row.catalogRev > entry.rev) {
          result.newer += 1;
          continue;
        }

        // 3. Soft-deleted by the user -> stays deleted, content untouched.
        if (row.deletedAt) {
          if (row.catalogKey === null) {
            await write(row, { catalogKey: entry.key, updatedAt: row.updatedAt });
            result.linked += 1;
          }
          continue;
        }

        // Newer fields an older peer dropped: the row is judged with the entry's values in them, but they
        // stay unset (see droppedFieldsFill).
        const fill = renamed ? null : droppedFieldsFill(row, managedFieldsFromRow(row), target);
        const rowFields = fill ?? managedFieldsFromRow(row);
        const rowHash = managedHash(rowFields);
        const mediaFill =
          row.mediaUrl !== entry.mediaUrl && followsCatalogMedia(row.mediaUrl) ? { mediaUrl: entry.mediaUrl } : {};
        if (renamed) {
          // 4. Found by fingerprint = renamed by its owner: link the key, keep the content.
          await write(row, { catalogKey: entry.key, updatedAt: row.updatedAt });
          result.linked += 1;
        } else if (rowHash === targetHash) {
          // 5. Already current -> bookkeeping without a timestamp (an empty/demo media fill is stamped).
          if ('mediaUrl' in mediaFill) {
            await write(row, { ...bookkeeping, ...mediaFill, ...stamp(row) });
            result.updated += 1;
          } else if (
            row.catalogKey !== entry.key ||
            row.catalogRev !== entry.rev ||
            row.catalogHash !== targetHash
          ) {
            await write(row, { ...bookkeeping, updatedAt: row.updatedAt });
            result.linked += 1;
          }
        } else if (
          holdsCatalogContent(row, rowFields) ||
          (row.catalogHash === null && rowMatchesLegacy(row, legacyValues) && newerFieldsAtDefaults(rowFields))
        ) {
          // 6. Untouched -> the catalog's current values. Untouched = what the catalog last wrote
          //    (allowing for fields an older writer couldn't store), or, for a row the catalog never
          //    wrote, an old seed's values. Once the catalog has written a row, a user edit that
          //    happens to equal an old seed's values is still an edit.
          const r = row;
          const content = keepDroppedFieldsUnset(contentData(target), row, rowFields, target);
          const update = async () => {
            await write(r, { ...content, ...mediaFill, ...bookkeeping, ...stamp(r) });
            result.updated += 1;
          };
          const holder = byName.get(target.name);
          if (holder && holder.id !== row.id) {
            // Maybe another built-in that a later entry renames away: retried after the loop.
            blocked.push({ key: entry.key, row, name: target.name, apply: update });
            pendingKey.set(row.id, entry.key);
            continue;
          }
          await update();
        } else {
          // 7. Edited by the user -> content left alone, key linked.
          if (row.catalogKey === null) {
            await write(row, { catalogKey: entry.key, updatedAt: row.updatedAt });
            result.linked += 1;
          }
        }
      }

      // A name that another entry's rename freed in this run is taken now, so a second run still
      // writes nothing. A name still held (e.g. by the user's own exercise) is skipped.
      for (let progress = true; progress; ) {
        progress = false;
        for (const b of [...blocked]) {
          const holder = byName.get(b.name);
          if (holder && holder.id !== b.row?.id) continue;
          await b.apply();
          blocked.splice(blocked.indexOf(b), 1);
          progress = true;
        }
      }
      for (const b of blocked) {
        const holder = byName.get(b.name)!.id;
        skip(
          b.heldBy
            ? `${b.key}: ${b.heldBy(holder)}`
            : b.row
              ? `${b.key}: renaming ${b.row.id} to "${b.name}" collides with ${holder}`
              : `${b.key}: name already taken by ${holder}`
        );
      }
      await options.beforeCommit?.(tx);
    },
    { timeout: 60_000 }
  );

  const changed = result.inserted + result.updated + result.linked;
  if (changed > 0 || result.skipped.length > 0) {
    log.log(
      `[catalog] ${entries.length} built-in exercises: ${result.inserted} added, ${result.updated} updated, ` +
        `${result.linked} linked, ${result.newer} newer, ${result.skipped.length} skipped`
    );
  }
  return result;
}
