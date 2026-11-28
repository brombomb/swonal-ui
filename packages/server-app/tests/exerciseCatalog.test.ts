import { createHash } from 'crypto';
import fs from 'fs';
import path from 'path';
import { describe, expect, it } from 'vitest';
import { seedDatabase } from '../prisma/seed';
import { prisma } from '../src/server/db';
import {
  CATALOG_EXERCISES,
  CatalogExercise,
  SWONAL_CATALOG_NAMESPACE,
} from '../src/server/services/exerciseCatalog';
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
const FIELDS: Record<keyof CatalogExercise, 'string' | 'number' | 'boolean' | 'number[]'> = {
  id: 'string',
  key: 'string',
  name: 'string',
  muscleGroup: 'string',
  accessory: 'string',
  recommendedHeight: 'number',
  recommendedRotation: 'number',
  recommendedAngle: 'number',
  allowedHeights: 'number[]',
  allowedRotations: 'number[]',
  allowedAngles: 'number[]',
  unilateral: 'boolean',
  notes: 'string',
  mediaUrl: 'string',
};
const ACCESSORIES = ['HANDLES', 'BAR', 'ROPE', 'BODYWEIGHT'];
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
    expect(RAW.exercises.length).toBe(50);
    for (const entry of RAW.exercises) {
      expect(Object.keys(entry).sort(), String(entry.key)).toEqual(Object.keys(FIELDS).sort());
      for (const [field, type] of Object.entries(FIELDS)) {
        const v = entry[field];
        const label = `${String(entry.key)}.${field}`;
        if (type === 'number[]') {
          expect(Array.isArray(v), label).toBe(true);
          expect((v as unknown[]).every((n) => Number.isInteger(n)), label).toBe(true);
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
      expect(ACCESSORIES, e.key).toContain(e.accessory);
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

describe('Fresh-install seed reads the catalog', () => {
  it('seeds exactly the catalog entries under their catalog ids, plus the demo data', async () => {
    // This file has its own copy of the test DB (tests/setup/isolateDatabase.ts): empty it, then seed.
    await prisma.setLog.deleteMany();
    await prisma.user.deleteMany(); // cascades sessions, templates, PRs, friends, music
    await prisma.exercise.deleteMany();
    await seedDatabase(prisma);

    const rows = await prisma.exercise.findMany();
    expect(rows.length).toBe(CATALOG_EXERCISES.length);
    const byId = new Map(rows.map((r) => [r.id, r]));
    for (const e of CATALOG_EXERCISES) {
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
    expect(await prisma.exercise.count()).toBe(CATALOG_EXERCISES.length);
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: bench.id } })).name).toBe('My Flat Bench');
    expect(await prisma.exercise.findUnique({ where: { name: bench.name } })).toBeNull();
  });
});
