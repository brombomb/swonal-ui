import rules from '../../catalog/program-import.json';
import { createHash } from 'crypto';
import fs from 'fs';
import path from 'path';
import { describe, expect, it } from 'vitest';
import { seedDatabase } from '../prisma/seed';
import { prisma } from '../src/server/db';
import {
  CATALOG_EXERCISES,
  CORE_CATALOG_EXERCISES,
  CatalogExercise,
  LEGACY_SEED,
  managedFieldsFromEntry,
  managedHash,
  part2Hash,
  SWONAL_CATALOG_NAMESPACE,
  validateCatalog,
} from '../src/server/services/exerciseCatalog';
import { ACCESSORIES } from '../src/server/accessories';
import { allowedSetError, ARM_POSITION_RANGES, parsePositionSet } from '../src/server/utils/armPositions';

// RFC 9562 UUIDv5 (SHA-1). The kiosk test computes the same ids with MessageDigest.
function uuidv5(namespace: string, name: string): string {
  const ns = Buffer.from(namespace.replace(/-/g, ''), 'hex');
  const bytes = createHash('sha1').update(Buffer.concat([ns, Buffer.from(name, 'utf8')])).digest().subarray(0, 16);
  bytes[6] = (bytes[6] & 0x0f) | 0x50;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const h = bytes.toString('hex');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

const CATALOG_DIR = path.resolve(__dirname, '../../catalog');
const RAW = JSON.parse(fs.readFileSync(path.join(CATALOG_DIR, 'exercises.json'), 'utf8')) as {
  exercises: Record<string, unknown>[];
};
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const FIELDS: Record<keyof CatalogExercise, 'string' | 'number' | 'boolean' | 'number[]' | 'string[]' | 'object'> = {
  id: 'string',
  key: 'string',
  rev: 'number',
  name: 'string',
  muscleGroup: 'string',
  muscleGroups: 'string[]',
  muscleProfile: 'object',
  accessory: 'string',
  recommendedHeight: 'number',
  recommendedRotation: 'number',
  recommendedAngle: 'number',
  allowedHeights: 'number[]',
  allowedRotations: 'number[]',
  allowedAngles: 'number[]',
  unilateral: 'boolean',
  sides: 'string',
  place: 'string',
  tracking: 'string',
  notes: 'string',
  mediaUrl: 'string',
};
const AXES = [
  ['height', 'recommendedHeight', 'allowedHeights'],
  ['rotation', 'recommendedRotation', 'allowedRotations'],
  ['angle', 'recommendedAngle', 'allowedAngles'],
] as const;

describe('Exercise catalog (packages/catalog/exercises.json)', () => {
  it('uuidv5 helper matches the RFC 9562 example', () => {
    expect(uuidv5('6ba7b810-9dad-11d1-80b4-00c04fd430c8', 'www.example.com')).toBe(
      '2ed6657d-e927-568b-95e1-2665a8aea6a2'
    );
  });

  it('every entry has exactly the known fields with the right types', () => {
    expect(RAW.exercises.length).toBe(331);
    for (const entry of RAW.exercises) {
      expect(Object.keys(entry).sort(), String(entry.key)).toEqual(Object.keys(FIELDS).sort());
      for (const [field, type] of Object.entries(FIELDS)) {
        const v = entry[field];
        const label = `${String(entry.key)}.${field}`;
        if (field === 'rev') expect(Number.isInteger(v) && (v as number) >= 1, label).toBe(true);
        if (type === 'number[]') {
          expect(Array.isArray(v), label).toBe(true);
          expect((v as unknown[]).every((n) => Number.isInteger(n)), label).toBe(true);
        } else if (type === 'string[]') {
          expect(Array.isArray(v), label).toBe(true);
          expect((v as unknown[]).every((n) => typeof n === 'string' && n.trim().length > 0), label).toBe(true);
        } else {
          expect(typeof v, label).toBe(type);
        }
        if (type === 'string') expect((v as string).trim().length, label).toBeGreaterThan(0);
      }
    }
  });

  it('keys, names and ids are unique; keys are slugs', () => {
    const keys = CATALOG_EXERCISES.map((e) => e.key);
    const names = CATALOG_EXERCISES.map((e) => e.name.trim().toLowerCase());
    const ids = CATALOG_EXERCISES.map((e) => e.id);
    expect(new Set(keys).size).toBe(keys.length);
    expect(new Set(names).size).toBe(names.length);
    expect(new Set(ids).size).toBe(ids.length);
    for (const key of keys) expect(key).toMatch(/^[a-z0-9]+(-[a-z0-9]+)*$/);
  });

  it('id is uuidv5(SWONAL_CATALOG_NAMESPACE, key), so it can never equal a random v4 id', () => {
    expect(SWONAL_CATALOG_NAMESPACE).toMatch(UUID_RE);
    for (const e of CATALOG_EXERCISES) {
      expect(e.id, e.key).toMatch(UUID_RE);
      expect(e.id, e.key).toBe(uuidv5(SWONAL_CATALOG_NAMESPACE, e.key));
      expect(e.id[14], `${e.key} version nibble`).toBe('5');
      expect('89ab', `${e.key} variant`).toContain(e.id[19]);
    }
  });

  it('accessory and arm positions are valid; allowed sets contain the recommended value', () => {
    for (const e of CATALOG_EXERCISES) {
      // Any accessory the app accepts (ankle straps since #31).
      expect(ACCESSORIES as readonly string[], e.key).toContain(e.accessory);
      for (const [axis, recommended, allowed] of AXES) {
        const { min, max } = ARM_POSITION_RANGES[axis];
        expect(e[recommended], `${e.key}.${recommended}`).toBeGreaterThanOrEqual(min);
        expect(e[recommended], `${e.key}.${recommended}`).toBeLessThanOrEqual(max);
        const set = e[allowed];
        expect([...set].sort((a, b) => a - b), `${e.key}.${allowed} sorted, no duplicates`).toEqual(
          [...new Set(set)]
        );
        for (const v of set) {
          expect(v, `${e.key}.${allowed}`).toBeGreaterThanOrEqual(min);
          expect(v, `${e.key}.${allowed}`).toBeLessThanOrEqual(max);
        }
      }
      // Both engines would add a missing recommended value on their own; the catalog must not rely on it.
      expect(allowedSetError(e), e.key).toBeNull();
    }
  });

  it('passes the runtime validation the startup reconcile runs', () => {
    expect(validateCatalog(CATALOG_EXERCISES, LEGACY_SEED)).toEqual([]);
  });

  it('lists the original 50 first; the newer moves after them are not in legacy-seed.json', () => {
    const legacyKeys = new Set(LEGACY_SEED.map((l) => l.key));
    expect(legacyKeys.size).toBe(50);
    expect(CATALOG_EXERCISES.slice(0, 50).every((e) => legacyKeys.has(e.key))).toBe(true);
    const newer = CATALOG_EXERCISES.slice(50);
    expect(newer).toHaveLength(281);
    for (const e of newer) expect(legacyKeys.has(e.key), e.key).toBe(false);
    // A newer move's name is no older seed's name either, so it can never adopt an old seed's row by name.
    const oldNames = new Set(LEGACY_SEED.flatMap((l) => l.values.map((v) => v.name.toLowerCase())));
    for (const e of newer) expect(oldNames.has(e.name.toLowerCase()), e.key).toBe(false);
    expect(newer.filter((e) => e.accessory === 'ANKLE_STRAPS').map((e) => e.key)).toHaveLength(9);
  });

  it('uses the attachment a Tonal uses for the moves fixed in rev 2; Barbell Bench Press keeps the bar version', () => {
    const fixed: Record<string, string> = {
      'bench-press': 'HANDLES',
      'standing-overhead-press': 'HANDLES',
      'front-raise': 'HANDLES',
      'goblet-squat': 'HANDLES',
      'straight-arm-pulldown': 'HANDLES',
      'upright-row': 'ROPE',
      'rotational-lift': 'ROPE',
    };
    for (const [key, accessory] of Object.entries(fixed)) {
      const e = CATALOG_EXERCISES.find((x) => x.key === key)!;
      expect(e.accessory, key).toBe(accessory);
      expect(e.rev, key).toBeGreaterThanOrEqual(2);
    }
    const bench = CATALOG_EXERCISES.find((e) => e.key === 'bench-press')!;
    const barbell = CATALOG_EXERCISES.find((e) => e.key === 'barbell-bench-press')!;
    expect(barbell).toMatchObject({ name: 'Barbell Bench Press', accessory: 'BAR', muscleGroup: 'Chest', rev: 1 });
    expect([barbell.recommendedHeight, barbell.recommendedAngle]).toEqual([bench.recommendedHeight, bench.recommendedAngle]);
  });

  it('a name or note that names an attachment agrees with the move’s accessory', () => {
    const words: [RegExp, string][] = [
      [/\bbar\b|barbell/i, 'BAR'],
      [/\brope\b/i, 'ROPE'],
      [/\bhandles?\b/i, 'HANDLES'],
      [/\bankle straps?\b/i, 'ANKLE_STRAPS'],
    ];
    for (const e of CATALOG_EXERCISES) {
      for (const [re, accessory] of words) {
        if (re.test(e.name)) expect(e.accessory, `${e.key} name`).toBe(accessory);
        if (re.test(e.notes)) expect(e.accessory, `${e.key} notes`).toBe(accessory);
      }
    }
  });

  it('managedHash: the cross-engine vectors the kiosk test asserts too', () => {
    const fields = (key: string) => managedFieldsFromEntry(CATALOG_EXERCISES.find((e) => e.key === key)!);
    const hash = (key: string) => managedHash(fields(key));
    expect(hash('bench-press')).toBe('0d7cbc15131718dfb44ea1fc5dec3995bb4928e73748ac6dbc2fc46f1c81e4e5');
    expect(hash('cable-fly')).toBe('a51e21fd8890debbfd1d1ea9a1cb321d39a9568b4b042f7c8ac0550409ac5c61');
    expect(hash('push-up')).toBe('4aa8ba7c46b2e9120674ccf3310cfd3bf388737666bc057150430c1b9b7b54c2');
    expect(hash('alternating-reverse-lunge')).toBe('0bdaed6e511beea242b760b5b27a2a142e7771f86b72c8fdf46339b4b478ee62');
    expect(hash('single-arm-chest-press')).toBe('92e8ace80b80499e3e4b0af9ea93cbf8005a395c4a0f1c748f04f0c53102889b');
    // The previous version's hash (no muscleGroups/sides/place/tracking), still recognised on upgrade.
    // Bench Press's is its rev 2 values (handles); the others are unchanged from that version.
    const old = (key: string) => part2Hash(fields(key));
    expect(old('bench-press')).toBe('094b6d567d412e2c3be3b608f369ebdaa9b46ce09b901e3f5776577427f0f0b6');
    expect(old('cable-fly')).toBe('587a6f4cf51635925d56f36cd3f73054d500baf5874a6cda37e2f216e00cb76c');
    expect(old('push-up')).toBe('a6e85ca5de43b203ca5bdbfe89396701b14f6ad10acce196ea50af64fefc6da4');
    expect(old('single-arm-chest-press')).toBe('2fd9ee850ffb1a8492177930dc89894f2d23ee0dab208711f929f3b4125bdf22');
    // The encoding itself: compact JSON, non-ASCII kept, only " and \\ escaped.
    expect(createHash('sha256').update(JSON.stringify(['Café — “quoted” \\ "x"', [], '', ''])).digest('hex')).toBe(
      '58bdc02873e5003fcf7df951857ba9107ae2acc9bb291f2ec608c8a42acba968'
    );
  });

  it('validation reports broken entries (the reconcile then writes nothing)', () => {
    const bench = CATALOG_EXERCISES.find((e) => e.key === 'bench-press')!;
    const check = (patch: Partial<CatalogExercise>) =>
      validateCatalog(CATALOG_EXERCISES.map((e) => (e.key === bench.key ? { ...e, ...patch } : e)));
    expect(check({ rev: 0 }).some((m) => m.includes('rev'))).toBe(true);
    expect(check({ name: '  ' }).some((m) => m.includes('name is blank'))).toBe(true);
    expect(check({ name: 'Cable Fly' }).some((m) => m.includes('duplicate name'))).toBe(true);
    expect(check({ allowedRotations: [5, 6] }).some((m) => m.includes('must include recommendedRotation'))).toBe(true);
    expect(check({ allowedRotations: [5, 4] }).some((m) => m.includes('sorted'))).toBe(true);
    expect(check({ recommendedHeight: 13 }).some((m) => m.includes('recommendedHeight'))).toBe(true);
    expect(check({ muscleGroups: [] }).some((m) => m.includes('muscleGroups is empty'))).toBe(true);
    expect(check({ muscleGroups: ['Chest', ' '] }).some((m) => m.includes('blank'))).toBe(true);
    expect(check({ muscleGroups: ['Chest', 'Chest'] }).some((m) => m.includes('duplicate'))).toBe(true);
    expect(check({ muscleGroups: ['Chest', ' Back '] }).some((m) => m.includes('spaces around it'))).toBe(true);
    expect(check({ muscleGroup: ' Chest', muscleGroups: [' Chest'] }).some((m) => m.includes('spaces around it'))).toBe(true);
    expect(check({ muscleGroups: ['Arms', 'Chest'] }).some((m) => m.includes('muscleGroups[0]'))).toBe(true);
    expect(check({ place: 'gym' as never }).some((m) => m.includes('place'))).toBe(true);
    expect(check({ sides: 'both' as never }).some((m) => m.includes('sides'))).toBe(true);
    expect(check({ sides: 'one-side' }).some((m) => m.includes('unilateral must be'))).toBe(true);
    expect(check({ tracking: 'sets' as never }).some((m) => m.includes('tracking'))).toBe(true);
    expect(validateCatalog(CATALOG_EXERCISES, [{ key: 'no-such-move', ids: [], values: [] }])).toHaveLength(1);
  });

  it('every mediaUrl exists in the server and kiosk media folders', () => {
    for (const e of CATALOG_EXERCISES) {
      expect(e.mediaUrl, e.key).toMatch(/^\/media\/[a-z0-9-]+\.svg$/);
      const file = path.basename(e.mediaUrl);
      expect(fs.existsSync(path.resolve(__dirname, '../data/media', file)), `server ${file}`).toBe(true);
      expect(
        fs.existsSync(path.resolve(__dirname, '../../android-kiosk/app/src/main/assets/media', file)),
        `kiosk ${file}`
      ).toBe(true);
    }
  });
});

describe('legacy-seed.json (the values older seeds wrote)', () => {
  const RAW_LEGACY = JSON.parse(fs.readFileSync(path.join(CATALOG_DIR, 'legacy-seed.json'), 'utf8')) as {
    entries: Array<{ key: string; ids: string[]; values: Array<Record<string, unknown>> }>;
  };

  it('covers the 50 original moves, each with its old kiosk id (a random v4 id) and seed values', () => {
    expect(RAW_LEGACY.entries).toHaveLength(50);
    const keys = new Set(CATALOG_EXERCISES.map((e) => e.key));
    const catalogIds = new Set(CATALOG_EXERCISES.map((e) => e.id));
    for (const l of RAW_LEGACY.entries) {
      expect(keys.has(l.key), l.key).toBe(true);
      expect(l.ids, l.key).toHaveLength(1);
      expect(l.ids[0], l.key).toMatch(UUID_RE);
      expect(l.ids[0][14], `${l.key} old id is v4`).toBe('4');
      expect(catalogIds.has(l.ids[0]), l.key).toBe(false);
      expect(l.values.length, l.key).toBeGreaterThan(0);
      for (const v of l.values) {
        expect(Object.keys(v).sort(), l.key).toEqual(
          // The 12 old columns: an older seed wrote none of the later fields.
          Object.keys(FIELDS)
            .filter((f) => !['id', 'key', 'rev', 'muscleGroups', 'muscleProfile', 'sides', 'place', 'tracking'].includes(f))
            .sort()
        );
      }
    }
  });

  it('lists the last seed’s values (each move’s rev 1) and the pre-#25 values (rotation 2)', () => {
    // Rev 1 of each original move is what the last seed wrote. A later rev or a new move is catalog
    // content, not an old seed's, and is not added to legacy-seed.json.
    for (const l of LEGACY_SEED) {
      const e = CATALOG_EXERCISES.find((x) => x.key === l.key)!;
      if (e.rev !== 1) continue;
      const {
        id: _id,
        key: _key,
        rev: _rev,
        muscleGroups: _muscleGroups,
        muscleProfile: _muscleProfile,
        sides: _sides,
        place: _place,
        tracking: _tracking,
        ...current
      } = e;
      expect(l.values, e.key).toContainEqual(current);
    }
    const bench = LEGACY_SEED.find((x) => x.key === 'bench-press')!;
    expect(bench.values[0]).toMatchObject({ recommendedHeight: 4, recommendedRotation: 2, allowedRotations: [] });
  });
});

describe('Fresh-install seed reads the catalog', () => {
  it('seeds exactly the core catalog entries under their catalog ids, plus the demo data', async () => {
    // This file has its own copy of the test DB (tests/setup/isolateDatabase.ts): empty it, then seed.
    await prisma.setLog.deleteMany();
    await prisma.user.deleteMany(); // cascades sessions, templates, PRs, friends, music
    await prisma.exercise.deleteMany();
    await seedDatabase(prisma);

    const rows = await prisma.exercise.findMany();
    expect(rows.length).toBe(CORE_CATALOG_EXERCISES.length);
    const byId = new Map(rows.map((r) => [r.id, r]));
    for (const e of CORE_CATALOG_EXERCISES) {
      const row = byId.get(e.id);
      expect(row, e.key).toBeDefined();
      expect({
        name: row!.name,
        muscleGroup: row!.muscleGroup,
        accessory: row!.accessory,
        recommendedHeight: row!.recommendedHeight,
        recommendedRotation: row!.recommendedRotation,
        recommendedAngle: row!.recommendedAngle,
        allowedHeights: parsePositionSet(row!.allowedHeights),
        allowedRotations: parsePositionSet(row!.allowedRotations),
        allowedAngles: parsePositionSet(row!.allowedAngles),
        unilateral: row!.unilateral,
        notes: row!.notes,
        mediaUrl: row!.mediaUrl,
      }).toEqual({
        name: e.name,
        muscleGroup: e.muscleGroup,
        accessory: e.accessory,
        recommendedHeight: e.recommendedHeight,
        recommendedRotation: e.recommendedRotation,
        recommendedAngle: e.recommendedAngle,
        allowedHeights: e.allowedHeights,
        allowedRotations: e.allowedRotations,
        allowedAngles: e.allowedAngles,
        unilateral: e.unilateral,
        notes: e.notes,
        mediaUrl: e.mediaUrl,
      });
    }
    // Same demo data as before the catalog moved.
    expect(await prisma.user.count()).toBe(2);
    expect(await prisma.workoutTemplate.count()).toBe(4);
    expect(await prisma.personalRecord.count()).toBe(24);
    expect(await prisma.setLog.count()).toBe(8);
  });

  it('re-running the seed after the owner renamed a built-in neither fails nor duplicates it', async () => {
    const bench = CATALOG_EXERCISES.find((e) => e.key === 'bench-press')!;
    await prisma.exercise.update({ where: { id: bench.id }, data: { name: 'My Flat Bench' } });
    await seedDatabase(prisma);
    expect(await prisma.exercise.count()).toBe(CORE_CATALOG_EXERCISES.length);
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: bench.id } })).name).toBe('My Flat Bench');
    expect(await prisma.exercise.findUnique({ where: { name: bench.name } })).toBeNull();
  });

  it('points the demo data at a renamed built-in, also one kept under an older install’s id', async () => {
    const bench = CATALOG_EXERCISES.find((e) => e.key === 'bench-press')!;
    const lat = CATALOG_EXERCISES.find((e) => e.key === 'lat-pulldown')!;
    // Bench Press renamed under its catalog id; Lat Pulldown held under an old id and renamed.
    await prisma.setLog.deleteMany();
    await prisma.user.deleteMany();
    await prisma.exercise.deleteMany();
    await seedDatabase(prisma);
    await prisma.setLog.deleteMany();
    await prisma.user.deleteMany();
    await prisma.exercise.update({ where: { id: bench.id }, data: { name: 'My Flat Bench' } });
    const latRow = await prisma.exercise.findUniqueOrThrow({ where: { id: lat.id } });
    await prisma.exercise.delete({ where: { id: lat.id } });
    const oldLat = await prisma.exercise.create({
      data: { ...latRow, id: 'f0e1d2c3-b4a5-4968-8776-655443322110', name: 'My Pulldown' },
    });
    await seedDatabase(prisma);

    expect(await prisma.exercise.count()).toBe(CORE_CATALOG_EXERCISES.length);
    for (const exerciseId of [bench.id, oldLat.id]) {
      expect(await prisma.personalRecord.count({ where: { exerciseId } }), exerciseId).toBeGreaterThan(0);
      expect(await prisma.setLog.count({ where: { exerciseId } }), exerciseId).toBeGreaterThan(0);
    }
    const blocks = (await prisma.workoutTemplate.findMany()).map((t) => t.blocksJson).join('\n');
    expect(blocks).toContain(bench.id);
    expect(blocks).toContain(oldLat.id);
    expect(await prisma.setLog.count()).toBe(8);
  });

  it('points the demo data at a built-in the catalog renamed', async () => {
    const bench = CATALOG_EXERCISES.find((e) => e.key === 'bench-press')!;
    await prisma.setLog.deleteMany();
    await prisma.user.deleteMany();
    await prisma.exercise.deleteMany();
    await seedDatabase(prisma);
    await prisma.setLog.deleteMany();
    await prisma.user.deleteMany();
    // A later catalog renames the untouched Bench Press; the demo data still says "Bench Press".
    await seedDatabase(
      prisma,
      CATALOG_EXERCISES.map((e) => (e.key === bench.key ? { ...e, rev: 2, name: 'Flat Bench Press' } : e))
    );
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: bench.id } })).name).toBe('Flat Bench Press');
    expect(await prisma.personalRecord.count({ where: { exerciseId: bench.id } })).toBeGreaterThan(0);
    expect(await prisma.setLog.count({ where: { exerciseId: bench.id } })).toBeGreaterThan(0);
    expect(await prisma.setLog.count()).toBe(8);
  });
});

it('keeps program movements separate from the core catalog', () => {
  const optional = new Set(rules.programKeys);
  const keys = CATALOG_EXERCISES.filter((entry) => optional.has(entry.key));
  expect(keys).toHaveLength(optional.size);
  expect(CATALOG_EXERCISES.length - keys.length).toBe(146);
});
