import { execSync } from 'child_process';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import {
  CATALOG_EXERCISES,
  CATALOG_INSERT_UPDATED_AT_MS,
  CatalogExercise,
  LEGACY_SEED,
  LegacyValues,
  managedFieldsFromEntry,
  managedFieldsFromRow,
  managedHash,
  part2Hash,
  reconcileExerciseCatalog,
} from '../src/server/services/exerciseCatalog';
import { serializePositionSet } from '../src/server/utils/armPositions';

const quietLog = { log: () => {}, warn: () => {} };

// The startup reconcile on a database of its own (the shared test DB has seed data and history).
describe('Exercise catalog reconcile (every start, existing installs)', () => {
  let tmpDir: string;
  let db: PrismaClient;
  const entry = (key: string) => CATALOG_EXERCISES.find((e) => e.key === key)!;
  const legacy = (key: string) => LEGACY_SEED.find((l) => l.key === key)!;
  /** The original 50 (the moves older seeds wrote, legacy-seed.json) and the moves added after them. */
  const ORIGINAL = CATALOG_EXERCISES.filter((e) => LEGACY_SEED.some((l) => l.key === e.key));
  const NEWER = CATALOG_EXERCISES.filter((e) => !ORIGINAL.includes(e));
  /** The pre-#25 values (rotation 2, no allowed sets) an older seed wrote, with media. */
  const preArmScales = (key: string) =>
    legacy(key).values.find((v) => v.mediaUrl !== null && v.allowedRotations.length === 0)!;
  const NOW = new Date('2026-11-28T10:00:00.000Z');
  const run = (entries: readonly CatalogExercise[] = CATALOG_EXERCISES, now: Date = NOW) =>
    reconcileExerciseCatalog(db, { entries, now, log: quietLog });
  const snapshot = async () => JSON.stringify(await db.exercise.findMany({ orderBy: { id: 'asc' } }));
  const withEntry = (key: string, patch: Partial<CatalogExercise>) =>
    CATALOG_EXERCISES.map((e) => (e.key === key ? { ...e, ...patch } : e));
  const targetHash = (key: string) => managedHash(managedFieldsFromEntry(entry(key)));

  /** A row as an older swonal seed wrote it: its own id, no catalog bookkeeping. */
  const insertLegacyRow = (values: LegacyValues, extra: Record<string, unknown> = {}) =>
    db.exercise.create({
      data: {
        name: values.name,
        muscleGroup: values.muscleGroup,
        accessory: values.accessory,
        recommendedHeight: values.recommendedHeight,
        recommendedRotation: values.recommendedRotation,
        recommendedAngle: values.recommendedAngle,
        allowedHeights: serializePositionSet(values.allowedHeights),
        allowedRotations: serializePositionSet(values.allowedRotations),
        allowedAngles: serializePositionSet(values.allowedAngles),
        unilateral: values.unilateral,
        notes: values.notes,
        mediaUrl: values.mediaUrl,
        updatedAt: new Date('2026-01-02T03:04:05.000Z'),
        ...extra,
      },
    });

  /** Every one of the 50 as an existing install has them: old seed values, own ids. */
  const insertOldInstall = async (idFor: (key: string) => string | undefined) => {
    for (const e of ORIGINAL) await insertLegacyRow(preArmScales(e.key), { id: idFor(e.key) });
  };

  beforeAll(() => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-catalog-test-'));
    const url = `file:${path.join(tmpDir, 'catalog.db')}`;
    execSync('npx prisma db push --skip-generate', {
      cwd: path.resolve(__dirname, '..'),
      env: { ...process.env, DATABASE_URL: url },
      stdio: 'ignore',
    });
    db = new PrismaClient({ datasources: { db: { url } } });
  }, 60_000);

  beforeEach(async () => {
    await db.exercise.deleteMany();
  });

  afterAll(async () => {
    await db?.$disconnect();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('fills a fresh database with every catalog exercise under its catalog id, at epoch + 1 ms', async () => {
    const result = await run();
    expect(result).toMatchObject({ inserted: CATALOG_EXERCISES.length, updated: 0, skipped: [], errors: [] });
    const rows = await db.exercise.findMany();
    expect(rows).toHaveLength(CATALOG_EXERCISES.length);
    for (const e of CATALOG_EXERCISES) {
      const row = rows.find((r) => r.id === e.id);
      expect(row, e.key).toBeDefined();
      expect(row).toMatchObject({ name: e.name, catalogKey: e.key, catalogRev: e.rev, mediaUrl: e.mediaUrl });
      expect(row!.catalogHash).toBe(targetHash(e.key));
      expect(managedHash(managedFieldsFromRow(row!))).toBe(row!.catalogHash);
      expect(row!.updatedAt.getTime()).toBe(CATALOG_INSERT_UPDATED_AT_MS);
      expect(row!.catalogAppliedAt?.getTime()).toBe(NOW.getTime());
    }
  });

  it('writes nothing when run again', async () => {
    await run();
    const before = await snapshot();
    expect(await run(CATALOG_EXERCISES, new Date(NOW.getTime() + 60_000))).toMatchObject({
      inserted: 0,
      updated: 0,
      linked: 0,
      skipped: [],
    });
    expect(await snapshot()).toBe(before);
  });

  it('updates an older server install (generated ids, pre-#25 values) in place, matched by name', async () => {
    await insertOldInstall(() => undefined);
    const before = await db.exercise.findMany();
    const result = await run();
    // Push-Up's positions never changed (#25 left it alone), but it is now off-Tonal: all 50 updated.
    // The newer moves are added.
    expect(result).toMatchObject({ inserted: NEWER.length, updated: 50, linked: 0, skipped: [] });
    for (const old of before) {
      const after = await db.exercise.findUniqueOrThrow({ where: { id: old.id } });
      const e = CATALOG_EXERCISES.find((x) => x.name === old.name)!;
      expect(after).toMatchObject({
        recommendedHeight: e.recommendedHeight,
        recommendedRotation: e.recommendedRotation,
        recommendedAngle: e.recommendedAngle,
        allowedHeights: serializePositionSet(e.allowedHeights),
        allowedRotations: serializePositionSet(e.allowedRotations),
        allowedAngles: serializePositionSet(e.allowedAngles),
        muscleGroups: JSON.stringify(e.muscleGroups),
        place: e.place,
        sides: e.sides,
        tracking: e.tracking,
        unilateral: e.unilateral,
        catalogKey: e.key,
        catalogRev: e.rev,
        catalogHash: targetHash(e.key),
      });
      expect(after.updatedAt.getTime(), e.key).toBe(old.updatedAt.getTime() + 1);
      expect(after.catalogAppliedAt?.getTime() ?? null, e.key).toBe(NOW.getTime());
    }
    // No second copy under the catalog id.
    expect(await db.exercise.count()).toBe(CATALOG_EXERCISES.length);
    const settled = await snapshot();
    await run();
    expect(await snapshot()).toBe(settled);
  });

  it('updates an older kiosk install in place, matched by its old fixed ids, even when renamed', async () => {
    await insertOldInstall((key) => legacy(key).ids[0]);
    const benchOldId = legacy('bench-press').ids[0];
    // The owner renamed one and edited nothing else: still recognised by its old id.
    await db.exercise.update({ where: { id: benchOldId }, data: { name: 'My Flat Bench', updatedAt: new Date(7_000) } });

    const result = await run();
    expect(result).toMatchObject({ inserted: NEWER.length, updated: 49, skipped: [] });
    for (const e of ORIGINAL) {
      const row = await db.exercise.findUniqueOrThrow({ where: { id: legacy(e.key).ids[0] } });
      expect(row.catalogKey, e.key).toBe(e.key);
    }
    // The renamed one is the owner's edit: key linked, content (name and old positions) kept.
    expect(await db.exercise.findUniqueOrThrow({ where: { id: benchOldId } })).toMatchObject({
      name: 'My Flat Bench',
      recommendedRotation: 2,
      catalogRev: null,
      catalogHash: null,
    });
    expect(await db.exercise.count()).toBe(CATALOG_EXERCISES.length);
    expect(await db.exercise.findUnique({ where: { id: entry('bench-press').id } })).toBeNull();
  });

  it('only links a row already holding the current values (no content write, updatedAt kept)', async () => {
    const { id: _id, key: _key, rev: _rev, ...current } = entry('bench-press');
    const row = await insertLegacyRow(current);
    expect((await run()).updated).toBe(0);
    const after = await db.exercise.findUniqueOrThrow({ where: { id: row.id } });
    expect(after).toMatchObject({ catalogKey: 'bench-press', catalogRev: entry('bench-press').rev, catalogHash: targetHash('bench-press') });
    expect(after.updatedAt.getTime()).toBe(row.updatedAt.getTime());
    expect(after.catalogAppliedAt).toBeNull();
  });

  it('leaves a row the user edited alone apart from linking its key', async () => {
    const row = await insertLegacyRow(preArmScales('bench-press'), { notes: 'My own cue' });
    await run();
    const after = await db.exercise.findUniqueOrThrow({ where: { id: row.id } });
    expect(after).toMatchObject({ notes: 'My own cue', recommendedRotation: 2, catalogKey: 'bench-press' });
    expect(after.catalogRev).toBeNull();
    expect(after.catalogHash).toBeNull();
    expect(after.updatedAt.getTime()).toBe(row.updatedAt.getTime());
  });

  it('never brings back a built-in the user deleted, and never changes it', async () => {
    const deletedAt = new Date('2026-03-01T00:00:00.000Z');
    const byName = await insertLegacyRow(preArmScales('bench-press'), { deletedAt });
    const byOldId = await insertLegacyRow(preArmScales('cable-fly'), { id: legacy('cable-fly').ids[0], deletedAt });
    const result = await run();
    expect(result.inserted).toBe(CATALOG_EXERCISES.length - 2);
    for (const row of [byName, byOldId]) {
      const after = await db.exercise.findUniqueOrThrow({ where: { id: row.id } });
      expect(after.deletedAt?.getTime()).toBe(deletedAt.getTime());
      expect(managedFieldsFromRow(after)).toEqual(managedFieldsFromRow(row));
      expect(after.updatedAt.getTime()).toBe(row.updatedAt.getTime());
      expect(after.catalogKey).not.toBeNull();
    }
    expect(await db.exercise.count({ where: { name: { in: ['Bench Press', 'Cable Fly'] } } })).toBe(2);
    expect(await db.exercise.findUnique({ where: { id: entry('bench-press').id } })).toBeNull();
    expect(await db.exercise.findUnique({ where: { id: entry('cable-fly').id } })).toBeNull();
    // Also once the deleted row carries its key, under any name.
    await db.exercise.update({ where: { id: byName.id }, data: { name: 'Gone', updatedAt: byName.updatedAt } });
    expect((await run()).inserted).toBe(0);
  });

  it('applies a bumped rev to an untouched row but not to an edited one', async () => {
    await run();
    const flyId = entry('cable-fly').id;
    const benchId = entry('bench-press').id;
    await db.exercise.update({ where: { id: flyId }, data: { notes: 'Edited on this box', updatedAt: new Date(5_000) } });
    const bumped = CATALOG_EXERCISES.map((e) =>
      e.key === 'bench-press' || e.key === 'cable-fly' ? { ...e, rev: e.rev + 1, notes: `${e.notes} (bumped)`, allowedRotations: [4, 5, 6] } : e
    );
    const later = new Date(NOW.getTime() + 60_000);
    expect((await run(bumped, later)).updated).toBe(1);

    const bench = await db.exercise.findUniqueOrThrow({ where: { id: benchId } });
    expect(bench).toMatchObject({
      notes: `${entry('bench-press').notes} (bumped)`,
      allowedRotations: '4,5,6',
      catalogRev: entry('bench-press').rev + 1,
    });
    expect(bench.updatedAt.getTime()).toBe(CATALOG_INSERT_UPDATED_AT_MS + 1);
    expect(bench.catalogAppliedAt?.getTime()).toBe(later.getTime());

    const fly = await db.exercise.findUniqueOrThrow({ where: { id: flyId } });
    expect(fly).toMatchObject({ notes: 'Edited on this box', catalogRev: entry('cable-fly').rev });
    expect(fly.updatedAt.getTime()).toBe(5_000);

    const settled = await snapshot();
    await run(bumped);
    expect(await snapshot()).toBe(settled);
  });

  it('applies a rename onto a name that a later entry renames away in the same run', async () => {
    await run();
    // The first entry takes Cable Fly's name; Cable Fly (later in the file) moves to a new one, and a
    // new move takes Lat Pulldown's name while Lat Pulldown moves on too.
    const first = CATALOG_EXERCISES[0];
    const newMove = { ...entry('cable-fly'), id: '0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a90', key: 'zz-chain-move', name: 'Lat Pulldown' };
    const renamed = [
      ...CATALOG_EXERCISES.map((e) =>
        e.key === first.key
          ? { ...e, rev: 2, name: 'Cable Fly' }
          : e.key === 'cable-fly'
            ? { ...e, rev: 2, name: 'Cable Fly (chain test)' }
            : e.key === 'lat-pulldown'
              ? { ...e, rev: 2, name: 'Lat Pulldown (chain test)' }
              : e
      ),
    ];
    renamed.splice(1, 0, newMove); // before Lat Pulldown
    const result = await run(renamed);
    expect(result).toMatchObject({ inserted: 1, updated: 3, skipped: [] });
    expect((await db.exercise.findUniqueOrThrow({ where: { id: first.id } })).name).toBe('Cable Fly');
    expect((await db.exercise.findUniqueOrThrow({ where: { id: entry('cable-fly').id } })).name).toBe('Cable Fly (chain test)');
    expect((await db.exercise.findUniqueOrThrow({ where: { id: newMove.id } })).name).toBe('Lat Pulldown');
    const settled = await snapshot();
    expect(await run(renamed)).toMatchObject({ inserted: 0, updated: 0, linked: 0, skipped: [] });
    expect(await snapshot()).toBe(settled);
  });

  it('on an old install, a new move taking a name that a set-aside rename gives up is added in the same run', async () => {
    await insertOldInstall(() => undefined); // own ids, no keys
    // Bench Press moves to Cable Fly's name (set aside until Cable Fly moves on), and a new move takes
    // the name "Bench Press". The old Bench Press row must not count as the user's own exercise.
    const newMove = { ...entry('bench-press'), id: '0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a91', key: 'zz-new-bench' };
    const renamed = [
      ...CATALOG_EXERCISES.map((e) =>
        e.key === 'bench-press'
          ? { ...e, rev: 2, name: 'Cable Fly' }
          : e.key === 'cable-fly'
            ? { ...e, rev: 2, name: 'Cable Fly (chain test)' }
            : e
      ),
      newMove,
    ];
    const result = await run(renamed);
    expect(result).toMatchObject({ inserted: NEWER.length + 1, skipped: [] }); // the test move and the newer moves
    expect(await db.exercise.findUnique({ where: { id: newMove.id } })).toMatchObject({ name: 'Bench Press', catalogKey: 'zz-new-bench' });
    expect(await db.exercise.count({ where: { catalogKey: 'bench-press', name: 'Cable Fly' } })).toBe(1);
    const settled = await snapshot();
    expect(await run(renamed)).toMatchObject({ inserted: 0, updated: 0, linked: 0, skipped: [] });
    expect(await snapshot()).toBe(settled);
  });

  it('on an old install, a new move earlier in the file waits for an original move to give up its name', async () => {
    await insertOldInstall(() => undefined); // own ids, no keys
    // A new "Bench Press" comes first in the file; the original moves to "Flat Bench Press".
    const newMove = { ...entry('bench-press'), id: '0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a92', key: 'zz-new-bench' };
    const renamed = [
      newMove,
      ...CATALOG_EXERCISES.map((e) => (e.key === 'bench-press' ? { ...e, rev: 2, name: 'Flat Bench Press' } : e)),
    ];
    const result = await run(renamed);
    expect(result).toMatchObject({ inserted: NEWER.length + 1, skipped: [] }); // the test move and the newer moves
    expect(await db.exercise.findUnique({ where: { id: newMove.id } })).toMatchObject({ name: 'Bench Press', catalogKey: 'zz-new-bench' });
    expect(await db.exercise.count({ where: { catalogKey: 'bench-press', name: 'Flat Bench Press' } })).toBe(1);
    const settled = await snapshot();
    expect(await run(renamed)).toMatchObject({ inserted: 0, updated: 0, linked: 0, skipped: [] });
    expect(await snapshot()).toBe(settled);
  });

  it('still skips a catalog rename onto the name of the user’s own exercise', async () => {
    await run();
    const mine = await db.exercise.create({ data: { name: 'My Own Move', muscleGroup: 'Legs' } });
    const result = await run(withEntry('bench-press', { rev: 2, name: 'My Own Move' }));
    expect(result.updated).toBe(0);
    expect(result.skipped).toEqual([`bench-press: renaming ${entry('bench-press').id} to "My Own Move" collides with ${mine.id}`]);
  });

  it('never downgrades: an older file leaves a newer rev alone', async () => {
    await run(withEntry('bench-press', { rev: entry('bench-press').rev + 1, notes: 'Rev 2 cue.' }));
    const afterV2 = await snapshot();
    expect(await run(CATALOG_EXERCISES, new Date(NOW.getTime() + 60_000))).toMatchObject({ updated: 0, linked: 0, newer: 1 });
    expect(await snapshot()).toBe(afterV2);
  });

  it('re-applies a newer rev to a row a peer synced back with an older rev and its hash', async () => {
    await run();
    const benchId = entry('bench-press').id;
    const v1 = await db.exercise.findUniqueOrThrow({ where: { id: benchId } });
    await db.exercise.update({ where: { id: benchId }, data: { updatedAt: new Date(9_000) } });
    const rev = entry('bench-press').rev + 1;
    expect((await run(withEntry('bench-press', { rev, notes: 'Rev 2 cue.' }))).updated).toBe(1);
    const after = await db.exercise.findUniqueOrThrow({ where: { id: benchId } });
    expect(after).toMatchObject({ notes: 'Rev 2 cue.', catalogRev: rev });
    expect(after.catalogHash).not.toBe(v1.catalogHash);
    expect(after.updatedAt.getTime()).toBe(9_001);
  });

  it('keeps an edit that equals an old seed’s values once the catalog has written the row', async () => {
    await run();
    const benchId = entry('bench-press').id;
    const old = preArmScales('bench-press');
    // The owner sets Bench Press back to the pre-#25 positions (rotation 2, no allowed sets).
    await db.exercise.update({
      where: { id: benchId },
      data: {
        recommendedHeight: old.recommendedHeight,
        recommendedRotation: old.recommendedRotation,
        recommendedAngle: old.recommendedAngle,
        allowedHeights: serializePositionSet(old.allowedHeights),
        allowedRotations: serializePositionSet(old.allowedRotations),
        allowedAngles: serializePositionSet(old.allowedAngles),
        updatedAt: new Date(5_000),
      },
    });
    const before = await snapshot();
    expect(await run(CATALOG_EXERCISES, new Date(NOW.getTime() + 60_000))).toMatchObject({ updated: 0, linked: 0 });
    expect(await snapshot()).toBe(before);
    expect(await db.exercise.findUniqueOrThrow({ where: { id: benchId } })).toMatchObject({
      recommendedRotation: 2,
      allowedRotations: '',
      catalogHash: targetHash('bench-press'),
    });
  });

  it('links a built-in its owner renamed and then deleted, keeps it deleted and does not add it back', async () => {
    const deletedAt = new Date('2026-03-01T00:00:00.000Z');
    const row = await insertLegacyRow({ ...preArmScales('bench-press'), name: 'My Flat Press' }, { deletedAt });
    expect((await run()).inserted).toBe(CATALOG_EXERCISES.length - 1);
    const after = await db.exercise.findUniqueOrThrow({ where: { id: row.id } });
    expect(after).toMatchObject({ name: 'My Flat Press', catalogKey: 'bench-press', recommendedRotation: 2 });
    expect(after.deletedAt?.getTime()).toBe(deletedAt.getTime());
    expect(after.updatedAt.getTime()).toBe(row.updatedAt.getTime());
    expect(await db.exercise.findUnique({ where: { id: entry('bench-press').id } })).toBeNull();
    expect(await db.exercise.count({ where: { name: 'Bench Press' } })).toBe(0);
    // A live renamed copy wins over the deleted one.
    await db.exercise.deleteMany();
    const dead = await insertLegacyRow({ ...preArmScales('bench-press'), name: 'Old Press' }, { deletedAt });
    const alive = await insertLegacyRow({ ...preArmScales('bench-press'), name: 'My Press' });
    await run();
    expect((await db.exercise.findUniqueOrThrow({ where: { id: alive.id } })).catalogKey).toBe('bench-press');
    expect((await db.exercise.findUniqueOrThrow({ where: { id: dead.id } })).catalogKey).toBeNull();
  });

  it('never touches the user’s own exercises', async () => {
    const mine = await db.exercise.create({ data: { name: 'My Garage Sled Push', muscleGroup: 'Legs', updatedAt: new Date(9_000) } });
    await run();
    expect(await db.exercise.findUniqueOrThrow({ where: { id: mine.id } })).toEqual(mine);
  });

  const newMove: CatalogExercise = {
    ...entry('bench-press'),
    id: '0f8e6a52-4c1d-5b7e-9a3f-2d5c8b1e7a90',
    key: 'zz-sled-push',
    rev: 1,
    name: 'Sled Push (test)',
    notes: 'A move newer than the original seed.',
  };

  it('adds a new catalog move to an existing install', async () => {
    await run();
    expect(await run([...CATALOG_EXERCISES, newMove])).toMatchObject({ inserted: 1, updated: 0 });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: newMove.id } })).toMatchObject({
      name: newMove.name,
      catalogKey: newMove.key,
      catalogRev: 1,
    });
  });

  it('leaves a user exercise named like a newer move alone and skips that move', async () => {
    const mine = await db.exercise.create({ data: { name: newMove.name, muscleGroup: 'Legs', updatedAt: new Date(9_000) } });
    const result = await run([...CATALOG_EXERCISES, newMove]);
    expect(result.skipped).toEqual([`zz-sled-push: the name "Sled Push (test)" belongs to a user exercise (${mine.id})`]);
    expect(await db.exercise.findUniqueOrThrow({ where: { id: mine.id } })).toEqual(mine);
    expect(await db.exercise.findUnique({ where: { id: newMove.id } })).toBeNull();
  });

  it('skips an entry whose matched row belongs to another catalog key', async () => {
    await db.exercise.create({
      data: { id: entry('bench-press').id, name: 'Something Else', muscleGroup: 'Chest', catalogKey: 'other-key' },
    });
    const result = await run();
    expect(result.skipped.some((s) => s.startsWith('bench-press'))).toBe(true);
    expect((await db.exercise.findUniqueOrThrow({ where: { id: entry('bench-press').id } })).name).toBe('Something Else');
  });

  it('links a built-in its owner renamed (found by its old values) instead of adding a duplicate', async () => {
    const row = await insertLegacyRow({ ...preArmScales('bench-press'), name: 'My Flat Press' });
    expect((await run()).inserted).toBe(CATALOG_EXERCISES.length - 1);
    const after = await db.exercise.findUniqueOrThrow({ where: { id: row.id } });
    expect(after).toMatchObject({ name: 'My Flat Press', recommendedRotation: 2, catalogKey: 'bench-press', catalogRev: null });
    expect(after.updatedAt.getTime()).toBe(row.updatedAt.getTime());
    expect(await db.exercise.count({ where: { name: 'Bench Press' } })).toBe(0);
  });

  it('skips an entry when several renamed rows match its old values', async () => {
    await insertLegacyRow({ ...preArmScales('bench-press'), name: 'Press A' });
    await insertLegacyRow({ ...preArmScales('bench-press'), name: 'Press B' });
    const result = await run();
    expect(result.skipped.some((m) => m.startsWith('bench-press'))).toBe(true);
    expect(await db.exercise.count({ where: { catalogKey: 'bench-press' } })).toBe(0);
  });

  it('does not link a renamed row that sits under another entry’s id', async () => {
    await insertLegacyRow({ ...preArmScales('bench-press'), name: 'Odd copy' }, { id: legacy('cable-fly').ids[0] });
    await run();
    expect(await db.exercise.findUnique({ where: { id: entry('bench-press').id } })).not.toBeNull();
    expect(await db.exercise.findUniqueOrThrow({ where: { id: legacy('cable-fly').ids[0] } })).toMatchObject({
      name: 'Odd copy',
      catalogKey: 'cable-fly',
      recommendedRotation: 2,
    });
  });

  it('does not take a row by name when the name sits on another entry’s row (renamed to it)', async () => {
    // Cable Fly's row (its catalog id) was renamed "Bench Press"; Face Pull's row (linked, generated id)
    // was renamed "Lat Pulldown". The real Bench Press and Lat Pulldown rows were renamed too.
    const fly = await insertLegacyRow({ ...preArmScales('cable-fly'), name: 'Bench Press' }, { id: entry('cable-fly').id });
    const face = await insertLegacyRow({ ...preArmScales('face-pull'), name: 'Lat Pulldown' }, { catalogKey: 'face-pull' });
    const bench = await insertLegacyRow({ ...preArmScales('bench-press'), name: 'My Flat Bench' });
    const lat = await insertLegacyRow({ ...preArmScales('lat-pulldown'), name: 'My Pulldown' });
    const result = await run();
    expect(result.skipped).toEqual([]);
    const keyOf = async (id: string) => (await db.exercise.findUniqueOrThrow({ where: { id } })).catalogKey;
    expect(await keyOf(fly.id)).toBe('cable-fly');
    expect(await keyOf(face.id)).toBe('face-pull');
    expect(await keyOf(bench.id)).toBe('bench-press');
    expect(await keyOf(lat.id)).toBe('lat-pulldown');
    expect(await db.exercise.count()).toBe(CATALOG_EXERCISES.length);
  });

  it('prefers a live row, then the newest, when several rows carry the key', async () => {
    const make = (name: string, ms: number, deleted = false) =>
      db.exercise.create({
        data: { name, muscleGroup: 'Chest', catalogKey: 'bench-press', catalogRev: 1, updatedAt: new Date(ms), deletedAt: deleted ? new Date(ms) : null },
      });
    const oldLive = await make('Old live copy', 1_000);
    const newLive = await make('New live copy', 2_000);
    await make('Deleted copy', 3_000, true);
    // The newest live copy holds what the catalog last wrote (its hash), so it is updated.
    const fresh = await db.exercise.findUniqueOrThrow({ where: { id: newLive.id } });
    await db.exercise.update({
      where: { id: newLive.id },
      data: { catalogHash: managedHash(managedFieldsFromRow(fresh)), updatedAt: fresh.updatedAt },
    });
    await run();
    expect((await db.exercise.findUniqueOrThrow({ where: { id: newLive.id } })).name).toBe('Bench Press');
    expect((await db.exercise.findUniqueOrThrow({ where: { id: oldLive.id } })).name).toBe('Old live copy');
  });

  it('keeps a custom demo URL on update; fills an empty, blank or built-in path', async () => {
    const custom = 'https://example.com/my-bench.mp4';
    const bench = await insertLegacyRow(preArmScales('bench-press'), { mediaUrl: custom });
    // The first server seed wrote no media at all.
    const fly = await insertLegacyRow(legacy('cable-fly').values[0]);
    expect(fly.mediaUrl).toBeNull();
    expect(await run()).toMatchObject({ updated: 2 });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: bench.id } })).toMatchObject({
      recommendedRotation: 4,
      catalogRev: entry('bench-press').rev,
      mediaUrl: custom,
    });
    expect((await db.exercise.findUniqueOrThrow({ where: { id: fly.id } })).mediaUrl).toBe(entry('cable-fly').mediaUrl);

    // A current row whose media was cleared (or is blank) gets the demo path back, stamped.
    const pushUpId = entry('push-up').id;
    await db.exercise.update({ where: { id: pushUpId }, data: { mediaUrl: '  ', updatedAt: new Date(5_000) } });
    const later = new Date(NOW.getTime() + 60_000);
    expect(await run(CATALOG_EXERCISES, later)).toMatchObject({ updated: 1 });
    const pushUp = await db.exercise.findUniqueOrThrow({ where: { id: pushUpId } });
    expect(pushUp.mediaUrl).toBe(entry('push-up').mediaUrl);
    expect(pushUp.updatedAt.getTime()).toBe(5_001);
    expect(pushUp.catalogAppliedAt?.getTime()).toBe(later.getTime());
  });

  // ---- Part 3: muscleGroups, place, sides, tracking ----

  /** A row as the previous version (part 2) left it: current old columns, its hash, no newer fields. */
  const insertPart2Row = (key: string, extra: Record<string, unknown> = {}) => {
    const e = entry(key);
    return insertLegacyRow(e, {
      id: e.id,
      catalogKey: e.key,
      catalogRev: 1,
      catalogHash: part2Hash(managedFieldsFromEntry(e)),
      ...extra,
    });
  };

  it('upgrading from the previous version: untouched rows count as untouched, only changed moves are rewritten', async () => {
    for (const e of ORIGINAL) await insertPart2Row(e.key);
    const before = new Map((await db.exercise.findMany()).map((r) => [r.id, r]));
    const result = await run();
    // Push-Up (now off-Tonal) and Alternating Reverse Lunge (now alternating) changed; the other 48
    // only get the new hash. The newer moves are added.
    expect(result).toMatchObject({ inserted: NEWER.length, updated: 2, linked: 48, newer: 0, skipped: [] });
    for (const e of ORIGINAL) {
      const after = await db.exercise.findUniqueOrThrow({ where: { id: e.id } });
      const old = before.get(e.id)!;
      const changed = e.key === 'push-up' || e.key === 'alternating-reverse-lunge';
      expect(after.catalogHash, e.key).toBe(targetHash(e.key));
      expect(after.catalogRev, e.key).toBe(e.rev);
      expect(after.updatedAt.getTime(), e.key).toBe(old.updatedAt.getTime() + (changed ? 1 : 0));
      expect(after.catalogAppliedAt?.getTime() ?? null, e.key).toBe(changed ? NOW.getTime() : null);
      if (!changed) expect([after.place, after.sides, after.tracking, after.muscleGroups], e.key).toEqual([null, null, null, null]);
    }
    expect(await db.exercise.findUniqueOrThrow({ where: { id: entry('push-up').id } })).toMatchObject({
      place: 'off-tonal',
      sides: 'together',
      tracking: 'reps',
      muscleGroups: '["Chest"]',
    });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: entry('alternating-reverse-lunge').id } })).toMatchObject({
      sides: 'alternating',
      unilateral: true,
    });
    const settled = await snapshot();
    expect(await run()).toMatchObject({ updated: 0, linked: 0 });
    expect(await snapshot()).toBe(settled);
  });

  it('upgrading from the previous version: a row edited there stays edited', async () => {
    await insertPart2Row('push-up', { notes: 'My own push-up cue' });
    await run();
    expect(await db.exercise.findUniqueOrThrow({ where: { id: entry('push-up').id } })).toMatchObject({
      notes: 'My own push-up cue',
      place: null,
      catalogRev: 1,
      catalogHash: part2Hash(managedFieldsFromEntry(entry('push-up'))),
    });
  });

  it('a previous-version hash no longer counts once a newer field was set on the row', async () => {
    // E.g. the owner marked Push-Up as on-Tonal on this version, and a previous-version peer then
    // synced its own hash onto the row (sync keeps fields an older peer doesn't send).
    await insertPart2Row('push-up', { place: 'tonal', sides: 'together', tracking: 'reps', muscleGroups: '["Chest"]' });
    await run();
    expect(await db.exercise.findUniqueOrThrow({ where: { id: entry('push-up').id } })).toMatchObject({ place: 'tonal' });
  });

  it('a row whose newer fields an older peer dropped counts as untouched, and they stay unset', async () => {
    // A newer engine wrote Push-Up (off-Tonal) and its hash; a previous-version peer synced the row
    // back without the fields it doesn't know, then this engine was upgraded. The row is judged with
    // the entry's values in those fields, but they are never stored: the same row could carry an owner's
    // change to one of them, made on a newer engine that still holds it, and a stored guess would reach
    // that engine with the next stamped write.
    const before = await insertPart2Row('push-up', {
      catalogRev: 2,
      catalogHash: targetHash('push-up'),
      updatedAt: new Date(7_000),
    });
    expect(await run()).toMatchObject({ updated: 0, linked: 0 });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: before.id } })).toEqual(before);
  });

  it('a dropped-fields row whose demo media is filled: stamped, the dropped fields stay unset', async () => {
    await insertPart2Row('push-up', {
      catalogRev: 2,
      catalogHash: targetHash('push-up'),
      mediaUrl: null,
      updatedAt: new Date(7_000),
    });
    expect(await run()).toMatchObject({ updated: 1 });
    const after = await db.exercise.findUniqueOrThrow({ where: { id: entry('push-up').id } });
    expect(after).toMatchObject({ mediaUrl: entry('push-up').mediaUrl, place: null, sides: null, tracking: null, muscleGroups: null });
    expect(after.updatedAt.getTime()).toBe(7_001);
    const settled = await snapshot();
    expect(await run()).toMatchObject({ updated: 0, linked: 0 });
    expect(await snapshot()).toBe(settled);
  });

  it('a dropped-fields row that holds an older rev is moved to the current rev, the dropped fields stay unset', async () => {
    const v1 = { ...entry('push-up'), rev: 1, notes: 'Old push-up cue.' };
    await insertPart2Row('push-up', {
      notes: v1.notes,
      catalogRev: 1,
      catalogHash: managedHash(managedFieldsFromEntry(v1)),
      updatedAt: new Date(7_000),
    });
    expect(await run()).toMatchObject({ updated: 1 });
    const after = await db.exercise.findUniqueOrThrow({ where: { id: entry('push-up').id } });
    expect(after).toMatchObject({
      notes: entry('push-up').notes,
      place: null,
      sides: null,
      tracking: null,
      muscleGroups: null,
      catalogRev: 2,
      catalogHash: targetHash('push-up'),
    });
    expect(after.updatedAt.getTime()).toBe(7_001);
    const settled = await snapshot();
    expect(await run()).toMatchObject({ updated: 0, linked: 0 });
    expect(await snapshot()).toBe(settled);
  });

  it('a row with only some newer fields dropped keeps the ones it holds and leaves the rest unset', async () => {
    await insertPart2Row('alternating-reverse-lunge', {
      catalogRev: 1,
      catalogHash: managedHash({ ...managedFieldsFromEntry(entry('alternating-reverse-lunge')), notes: 'Old cue.' }),
      notes: 'Old cue.',
      sides: 'alternating',
      unilateral: true,
      updatedAt: new Date(7_000),
    });
    expect(await run()).toMatchObject({ updated: 1 });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: entry('alternating-reverse-lunge').id } })).toMatchObject({
      notes: entry('alternating-reverse-lunge').notes,
      sides: 'alternating',
      place: null,
      tracking: null,
      muscleGroups: null,
      catalogHash: targetHash('alternating-reverse-lunge'),
    });
  });

  it('a dropped field the catalog changes is written; the ones it keeps stay unset', async () => {
    // Push-Up as a newer engine's rev 1 wrote it (on-Tonal, its hash), the fields then dropped by an
    // older peer. Rev 2 makes it off-Tonal: that is the catalog's change, so it is stored.
    const v1 = { ...entry('push-up'), rev: 1, place: 'tonal' as const };
    await insertPart2Row('push-up', { catalogRev: 1, catalogHash: managedHash(managedFieldsFromEntry(v1)), updatedAt: new Date(7_000) });
    expect(await run()).toMatchObject({ updated: 1 });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: entry('push-up').id } })).toMatchObject({
      place: 'off-tonal',
      sides: null,
      tracking: null,
      muscleGroups: null,
      catalogRev: 2,
      catalogHash: targetHash('push-up'),
    });
    const settled = await snapshot();
    expect(await run()).toMatchObject({ updated: 0, linked: 0 });
    expect(await snapshot()).toBe(settled);
  });

  it('a dropped field is recognised by its hash when the new rev changes it back to the default', async () => {
    // Push-Up as rev 2 wrote it (off-Tonal), the fields then dropped by an older peer. A rev 3 that makes
    // it on-Tonal again and changes its notes still applies: the hash proves the row held off-Tonal.
    await insertPart2Row('push-up', { catalogRev: 2, catalogHash: targetHash('push-up'), updatedAt: new Date(7_000) });
    const rev3 = withEntry('push-up', { rev: 3, place: 'tonal', notes: 'New push-up cue.' });
    expect(await run(rev3)).toMatchObject({ updated: 1, skipped: [] });
    const after = await db.exercise.findUniqueOrThrow({ where: { id: entry('push-up').id } });
    expect(after).toMatchObject({
      notes: 'New push-up cue.',
      place: 'tonal',
      sides: null,
      tracking: null,
      muscleGroups: null,
      catalogRev: 3,
      catalogHash: managedHash(managedFieldsFromEntry(rev3.find((e) => e.key === 'push-up')!)),
    });
    expect(after.updatedAt.getTime()).toBe(7_001);
    const settled = await snapshot();
    expect(await run(rev3)).toMatchObject({ updated: 0, linked: 0 });
    expect(await snapshot()).toBe(settled);
  });

  it('keeps an owner’s change to a newer field, also back to its default', async () => {
    await run();
    const pushUpId = entry('push-up').id;
    await db.exercise.update({ where: { id: pushUpId }, data: { place: 'tonal', updatedAt: new Date(5_000) } });
    const before = await snapshot();
    expect(await run(CATALOG_EXERCISES, new Date(NOW.getTime() + 60_000))).toMatchObject({ updated: 0, linked: 0 });
    expect(await snapshot()).toBe(before);
  });

  it('an old seed’s row with a newer field changed is the owner’s edit, not an old seed row', async () => {
    const row = await insertLegacyRow(preArmScales('bench-press'), { tracking: 'time' });
    await run();
    expect(await db.exercise.findUniqueOrThrow({ where: { id: row.id } })).toMatchObject({
      recommendedRotation: 2,
      tracking: 'time',
      catalogKey: 'bench-press',
      catalogHash: null,
    });
  });

  it('a newer move never takes a differently named user exercise that holds its values', async () => {
    // The user's own exercise, made before the move existed, with exactly the new move's values.
    const mine = await insertLegacyRow({ ...newMove, name: 'My Sled Push' }, { updatedAt: new Date(9_000) });
    const result = await run([...CATALOG_EXERCISES, newMove]);
    expect(result).toMatchObject({ inserted: CATALOG_EXERCISES.length + 1, skipped: [] });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: mine.id } })).toEqual(mine);
    expect(await db.exercise.findUniqueOrThrow({ where: { id: newMove.id } })).toMatchObject({
      name: newMove.name,
      catalogKey: newMove.key,
    });
  });

  // ---- The moves added after the original 50 ----

  it('an install with only the original 50 gets exactly the newer moves added, nothing else changes, rerun silent', async () => {
    // The catalog before this version held exactly these 50 entries, with these values.
    await run(ORIGINAL);
    const mine = await db.exercise.create({ data: { name: 'My Garage Sled Push', muscleGroup: 'Legs', updatedAt: new Date(9_000) } });
    const before = await db.exercise.findMany({ orderBy: { id: 'asc' } });
    const later = new Date(NOW.getTime() + 60_000);
    const result = await run(CATALOG_EXERCISES, later);
    expect(result).toMatchObject({ inserted: NEWER.length, updated: 0, linked: 0, newer: 0, skipped: [], errors: [] });
    expect(NEWER).toHaveLength(281);
    for (const row of before) {
      expect(await db.exercise.findUniqueOrThrow({ where: { id: row.id } }), row.name).toEqual(row);
    }
    expect(await db.exercise.findUniqueOrThrow({ where: { id: mine.id } })).toEqual(mine);
    for (const e of NEWER) {
      const row = await db.exercise.findUniqueOrThrow({ where: { id: e.id } });
      expect(row, e.key).toMatchObject({
        name: e.name,
        muscleGroup: e.muscleGroup,
        muscleGroups: JSON.stringify(e.muscleGroups),
        accessory: e.accessory,
        unilateral: e.unilateral,
        sides: e.sides,
        place: e.place,
        tracking: e.tracking,
        notes: e.notes,
        mediaUrl: e.mediaUrl,
        catalogKey: e.key,
        catalogRev: 1,
        catalogHash: targetHash(e.key),
      });
      expect(row.updatedAt.getTime(), e.key).toBe(CATALOG_INSERT_UPDATED_AT_MS);
      expect(row.catalogAppliedAt?.getTime(), e.key).toBe(later.getTime());
    }
    expect(await db.exercise.count()).toBe(CATALOG_EXERCISES.length + 1);
    const settled = await snapshot();
    expect(await run(CATALOG_EXERCISES, new Date(later.getTime() + 60_000))).toMatchObject({ inserted: 0, updated: 0, linked: 0 });
    expect(await snapshot()).toBe(settled);
  });

  it('a user’s own exercise named like one of the newer moves stays theirs; only that move is skipped', async () => {
    await run(ORIGINAL);
    const mine = await db.exercise.create({
      data: { name: 'Skull Crusher', muscleGroup: 'Triceps', notes: 'My EZ-bar version', updatedAt: new Date(9_000) },
    });
    const result = await run();
    expect(result.inserted).toBe(NEWER.length - 1);
    expect(result.skipped).toEqual([`skull-crusher: the name "Skull Crusher" belongs to a user exercise (${mine.id})`]);
    expect(await db.exercise.findUniqueOrThrow({ where: { id: mine.id } })).toEqual(mine);
    expect(await db.exercise.findUnique({ where: { id: entry('skull-crusher').id } })).toBeNull();
    // Still the user's on every later start.
    expect(await run()).toMatchObject({ inserted: 0, updated: 0, linked: 0 });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: mine.id } })).toEqual(mine);
  });

  // ---- Attachment fix (rev 2): moves that use a different attachment on a real Tonal ----

  /** The values these entries had at rev 1, before the attachment fix. */
  const BEFORE_ATTACHMENT_FIX: Record<string, Partial<CatalogExercise>> = {
    'bench-press': { accessory: 'BAR', notes: 'Flat bench barbell press with Smart Bar.' },
    'standing-overhead-press': { accessory: 'BAR', notes: 'Strict vertical barbell press overhead.' },
    'front-raise': { accessory: 'BAR', notes: 'Raise Smart Bar to eye level.' },
    'upright-row': { accessory: 'BAR' },
    'goblet-squat': { accessory: 'BAR', notes: 'Front-racked Smart Bar squat.' },
    'rotational-lift': { accessory: 'HANDLES' },
    'straight-arm-pulldown': { accessory: 'ROPE', notes: 'Lock elbows slightly and sweep rope to thighs.' },
  };
  /** The catalog file as it was before the fix (no Barbell Bench Press yet). */
  const BEFORE_FIX_CATALOG = CATALOG_EXERCISES.filter((e) => e.key !== 'barbell-bench-press').map((e) =>
    BEFORE_ATTACHMENT_FIX[e.key] ? { ...e, ...BEFORE_ATTACHMENT_FIX[e.key], rev: 1 } : e
  );

  it('the attachment fix reaches an install on the previous catalog; an edited move and an older file are left alone', async () => {
    await run(BEFORE_FIX_CATALOG);
    const frontRaiseId = entry('front-raise').id;
    await db.exercise.update({ where: { id: frontRaiseId }, data: { notes: 'My own bar cue', updatedAt: new Date(5_000) } });
    const before = await db.exercise.findMany();
    const later = new Date(NOW.getTime() + 60_000);

    const result = await run(CATALOG_EXERCISES, later);
    expect(result).toMatchObject({ inserted: 1, updated: 6, linked: 0, newer: 0, skipped: [], errors: [] });
    for (const key of Object.keys(BEFORE_ATTACHMENT_FIX).filter((k) => k !== 'front-raise')) {
      const e = entry(key);
      const row = await db.exercise.findUniqueOrThrow({ where: { id: e.id } }); // same id: routines and set logs still point at it
      expect(row, key).toMatchObject({ accessory: e.accessory, notes: e.notes, catalogRev: 2, catalogHash: targetHash(key) });
      expect(row.updatedAt.getTime(), key).toBe(CATALOG_INSERT_UPDATED_AT_MS + 1);
      expect(row.catalogAppliedAt?.getTime(), key).toBe(later.getTime());
    }
    // The owner edited Front Raise: it keeps its content (and the bar) and stays at rev 1.
    expect(await db.exercise.findUniqueOrThrow({ where: { id: frontRaiseId } })).toMatchObject({
      accessory: 'BAR',
      notes: 'My own bar cue',
      catalogRev: 1,
    });
    expect(await db.exercise.findUniqueOrThrow({ where: { id: entry('barbell-bench-press').id } })).toMatchObject({
      name: 'Barbell Bench Press',
      accessory: 'BAR',
      catalogRev: 1,
    });
    // Every other move is unchanged.
    for (const old of before.filter((r) => !(r.catalogKey! in BEFORE_ATTACHMENT_FIX))) {
      expect(await db.exercise.findUniqueOrThrow({ where: { id: old.id } }), old.name).toEqual(old);
    }

    const settled = await snapshot();
    expect(await run(CATALOG_EXERCISES, new Date(later.getTime() + 60_000))).toMatchObject({ inserted: 0, updated: 0, linked: 0 });
    expect(await snapshot()).toBe(settled);
    // A peer still on the previous file (e.g. a kiosk not yet updated) never moves them back.
    expect(await run(BEFORE_FIX_CATALOG, new Date(later.getTime() + 120_000))).toMatchObject({ updated: 0, linked: 0, newer: 6 });
    expect(await snapshot()).toBe(settled);
  });

  it('does not apply an invalid catalog', async () => {
    const result = await run(withEntry('bench-press', { allowedRotations: [5, 6] }));
    expect(result.errors.length).toBeGreaterThan(0);
    expect(await db.exercise.count()).toBe(0);
  });
});
