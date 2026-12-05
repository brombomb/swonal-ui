import { execSync } from 'child_process';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { CATALOG_EXERCISES, reconcileExerciseCatalog } from '../src/server/services/exerciseCatalog';
import {
  ensureExerciseColumns,
  ensureSetLogColumns,
  ensureWorkoutSessionColumns,
  runStartupSchemaUpgrades,
} from '../src/server/services/schemaUpgrade';

const SERVER_DIR = path.resolve(__dirname, '..');
const ADDED = ['catalogKey', 'catalogRev', 'catalogHash', 'catalogAppliedAt', 'muscleGroups', 'place', 'sides', 'tracking'];

// An install made before the catalog columns, updated without `prisma db push`.
describe('Exercise columns added at startup (no prisma db push)', () => {
  let tmpDir: string;
  let url: string;
  let db: PrismaClient;
  const columns = async () =>
    (await db.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("Exercise")')).map((c) => c.name);

  beforeAll(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-schema-test-'));
    url = `file:${path.join(tmpDir, 'old.db')}`;
    execSync('npx prisma db push --skip-generate', { cwd: SERVER_DIR, env: { ...process.env, DATABASE_URL: url }, stdio: 'ignore' });
    db = new PrismaClient({ datasources: { db: { url } } });
    // Back to the Exercise table an older release created.
    await db.$executeRawUnsafe('DROP INDEX "Exercise_catalogKey_idx"');
    for (const c of ADDED) await db.$executeRawUnsafe(`ALTER TABLE "Exercise" DROP COLUMN "${c}"`);
    for (const c of ['userId', 'deletedAtMs', 'revisionMs']) await db.$executeRawUnsafe(`ALTER TABLE "SetLog" DROP COLUMN "${c}"`);
    for (const c of ['deletedAtMs', 'revisionMs']) {
      await db.$executeRawUnsafe(`ALTER TABLE "WorkoutSession" DROP COLUMN "${c}"`);
    }
    await db.$executeRawUnsafe(
      `INSERT INTO "Exercise" ("id", "name", "muscleGroup", "unilateral", "updatedAt") VALUES ('old-row', 'Old Row', 'Back', 1, 1000)`
    );
  }, 60_000);

  afterAll(async () => {
    await db.$disconnect();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('adds the missing columns as nullable, keeps the rows, and runs once', async () => {
    expect(await columns()).not.toContain('place');
    expect((await ensureExerciseColumns(db)).sort()).toEqual([...ADDED].sort());
    expect(await columns()).toEqual(expect.arrayContaining(ADDED));
    expect(await db.exercise.findUniqueOrThrow({ where: { id: 'old-row' } })).toMatchObject({
      name: 'Old Row',
      unilateral: true,
      place: null,
      sides: null,
      tracking: null,
      muscleGroups: null,
      catalogKey: null,
    });
    expect(await ensureExerciseColumns(db)).toEqual([]);
  });

  it('adds the SetLog columns once', async () => {
    expect(await ensureSetLogColumns(db)).toEqual(['userId', 'deletedAtMs', 'revisionMs']);
    expect(await ensureSetLogColumns(db)).toEqual([]);
  });

  it('adds the WorkoutSession history-edit columns once', async () => {
    expect(await ensureWorkoutSessionColumns(db)).toEqual(['deletedAtMs', 'revisionMs']);
    expect(await ensureWorkoutSessionColumns(db)).toEqual([]);
  });

  it('leaves nothing for `prisma db push` to change', () => {
    // --exit-code: 0 = no difference, 2 = a difference.
    expect(() =>
      execSync(`npx prisma migrate diff --from-url "${url}" --to-schema-datamodel prisma/schema.prisma --exit-code`, {
        cwd: SERVER_DIR,
        stdio: 'pipe',
      })
    ).not.toThrow();
  });

  it('adds the catalogKey index when only the column made it (an interrupted start)', async () => {
    await db.$executeRawUnsafe('DROP INDEX "Exercise_catalogKey_idx"');
    expect(await ensureExerciseColumns(db)).toEqual([]);
    const index = await db.$queryRawUnsafe<Array<{ name: string }>>(
      `SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'Exercise_catalogKey_idx'`
    );
    expect(index).toHaveLength(1);
  });

  it('still leaves nothing for `prisma db push` to change', () => {
    expect(() =>
      execSync(`npx prisma migrate diff --from-url "${url}" --to-schema-datamodel prisma/schema.prisma --exit-code`, {
        cwd: SERVER_DIR,
        stdio: 'pipe',
      })
    ).not.toThrow();
  });

  it('the catalog then applies on the upgraded table', async () => {
    const result = await reconcileExerciseCatalog(db, { log: { log: () => {}, warn: () => {} } });
    expect(result).toMatchObject({ inserted: CATALOG_EXERCISES.length, errors: [] });
  });
});

// HTTP and MCP stdio can start together on an old database: both see the SetLog columns missing.
describe('ensureSetLogColumns when another process adds the columns first', () => {
  const racingClient = (columnAfterFailure: boolean) => {
    const addedByOther: string[] = [];
    return {
      $queryRawUnsafe: async () => [{ name: 'id' }, ...addedByOther.map((name) => ({ name }))],
      $executeRawUnsafe: async (sql: string) => {
        const name = /ADD COLUMN "(\w+)"/.exec(sql)![1];
        if (columnAfterFailure) addedByOther.push(name);
        throw new Error(`duplicate column name: ${name}`);
      },
    } as unknown as PrismaClient;
  };

  it('counts the columns as added by the other process', async () => {
    expect(await ensureSetLogColumns(racingClient(true), () => {})).toEqual([]);
  });

  it('rethrows when a column is still missing', async () => {
    await expect(ensureSetLogColumns(racingClient(false), () => {})).rejects.toThrow('duplicate column name');
  });
});

// Both entry points (HTTP and MCP stdio) run these; a SetLog or User failure must stop startup in both.
describe('runStartupSchemaUpgrades', () => {
  const failingClient = (failOn: 'Exercise' | 'WorkoutTemplate' | 'SetLog' | 'WorkoutSession' | 'User') =>
    ({
      $queryRawUnsafe: async (sql: string) => {
        if (sql.includes(`"${failOn}"`)) throw new Error(`locked: ${failOn}`);
        return [{ name: 'id' }];
      },
      $executeRawUnsafe: async () => 0,
    }) as unknown as PrismaClient;
  const quiet = () => {};

  it('rethrows a failed SetLog upgrade', async () => {
    await expect(runStartupSchemaUpgrades(failingClient('SetLog'), quiet, quiet)).rejects.toThrow('locked: SetLog');
  });

  it('rethrows a failed WorkoutSession upgrade (workout reads select deletedAtMs)', async () => {
    await expect(runStartupSchemaUpgrades(failingClient('WorkoutSession'), quiet, quiet)).rejects.toThrow(
      'locked: WorkoutSession'
    );
  });

  it('does not stop when another process added the User column first', async () => {
    let pragmaCalls = 0;
    const raced = {
      $queryRawUnsafe: async (sql: string) => {
        if (!sql.includes('"User"')) return [{ name: 'id' }];
        pragmaCalls++;
        // First look: missing. After the failed ALTER: the other process has added it.
        return pragmaCalls === 1 ? [{ name: 'id' }] : [{ name: 'id' }, { name: 'weekStart' }];
      },
      $executeRawUnsafe: async (sql: string) => {
        if (sql.includes('"User"')) throw new Error('duplicate column name: weekStart');
        return 0;
      },
    } as unknown as PrismaClient;
    await expect(runStartupSchemaUpgrades(raced, quiet, quiet)).resolves.toBeUndefined();
  });

  it('still stops when the User ALTER fails and the column is still missing', async () => {
    const broken = {
      $queryRawUnsafe: async () => [{ name: 'id' }],
      $executeRawUnsafe: async (sql: string) => {
        if (sql.includes('"User"')) throw new Error('disk I/O error');
        return 0;
      },
    } as unknown as PrismaClient;
    await expect(runStartupSchemaUpgrades(broken, quiet, quiet)).rejects.toThrow('disk I/O error');
  });

  it('logs a failed Exercise upgrade and carries on to SetLog', async () => {
    const errors: string[] = [];
    const client = failingClient('Exercise');
    await expect(runStartupSchemaUpgrades(client, quiet, (m) => errors.push(m))).resolves.toBeUndefined();
    expect(errors).toEqual(['[schema] adding Exercise columns failed:']);
  });

  it('rethrows a failed User upgrade (user reads select weekStart)', async () => {
    await expect(runStartupSchemaUpgrades(failingClient('User'), quiet, quiet)).rejects.toThrow('locked: User');
  });

  it('logs a failed WorkoutTemplate upgrade and carries on to SetLog', async () => {
    const errors: string[] = [];
    const client = failingClient('WorkoutTemplate');
    await expect(runStartupSchemaUpgrades(client, quiet, (m) => errors.push(m))).resolves.toBeUndefined();
    expect(errors).toEqual(['[schema] adding WorkoutTemplate columns failed:']);
  });
});
