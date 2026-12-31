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
import { runPrisma } from './setup/prismaCli';

const ADDED = ['videoPackMediaUrl', 'catalogKey', 'catalogRev', 'catalogHash', 'catalogAppliedAt', 'muscleGroups', 'place', 'sides', 'tracking'];
const SET_LOG_ADDED = ['userId', 'deletedAtMs', 'revisionMs', 'assistedReps', 'assistedVolumeLb'];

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
    runPrisma(['db', 'push', '--skip-generate'], { ...process.env, DATABASE_URL: url });
    db = new PrismaClient({ datasources: { db: { url } } });
    // Back to the Exercise table an older release created.
    await db.$executeRawUnsafe('DROP INDEX "Exercise_catalogKey_idx"');
    for (const c of ADDED) await db.$executeRawUnsafe(`ALTER TABLE "Exercise" DROP COLUMN "${c}"`);
    for (const c of SET_LOG_ADDED) await db.$executeRawUnsafe(`ALTER TABLE "SetLog" DROP COLUMN "${c}"`);
    for (const c of ['deletedAtMs', 'revisionMs', 'checkInJson']) {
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
    expect(await ensureSetLogColumns(db)).toEqual(SET_LOG_ADDED);
    expect(await ensureSetLogColumns(db)).toEqual([]);
  });

  it('adds the WorkoutSession history-edit columns once', async () => {
    expect(await ensureWorkoutSessionColumns(db)).toEqual(['deletedAtMs', 'revisionMs', 'checkInJson']);
    expect(await ensureWorkoutSessionColumns(db)).toEqual([]);
  });

  it('creates the program table and index on upgrade and can run twice', async () => {
    await db.$executeRaw`DROP TABLE "TrainingProgramDay"`;
    await db.$executeRaw`DROP TABLE "TrainingProgram"`;
    await db.$executeRaw`DROP TABLE "ProgramDeletion"`;
    await runStartupSchemaUpgrades(db);
    await db.programDeletion.create({ data: { id: '00000000-0000-4000-8000-000000000001', userId: 'old-row', deletedAtMs: 1 } });
    await runStartupSchemaUpgrades(db);
    expect(await db.trainingProgram.count()).toBe(0);
    expect(await db.programDeletion.count()).toBe(1);
  });

  it('leaves nothing for `prisma db push` to change', () => {
    // --exit-code: 0 = no difference, 2 = a difference.
    expect(() =>
      runPrisma(['migrate', 'diff', '--from-url', url, '--to-schema-datamodel', 'prisma/schema.prisma', '--exit-code'])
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
      runPrisma(['migrate', 'diff', '--from-url', url, '--to-schema-datamodel', 'prisma/schema.prisma', '--exit-code'])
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
      $executeRaw: async () => 0,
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
      $executeRaw: async () => 0,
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
        // First look: missing. After the failed ALTER: the other process has added them.
        return pragmaCalls === 1
          ? [{ name: 'id' }]
          : [{ name: 'id' }, { name: 'weekStart' }, { name: 'screenPrefsJson' }, { name: 'screenPrefsUpdatedAtMs' }, { name: 'screenPrefsChangedAt' }];
      },
      $executeRaw: async () => 0,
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
      $executeRaw: async () => 0,
      $executeRawUnsafe: async (sql: string) => {
        if (sql.includes('"User"')) throw new Error('disk I/O error');
        return 0;
      },
    } as unknown as PrismaClient;
    await expect(runStartupSchemaUpgrades(broken, quiet, quiet)).rejects.toThrow('disk I/O error');
  });

  it('rethrows a failed SetLog plan-column upgrade too (set reads and writes need those columns as well)', async () => {
    const client = {
      $queryRawUnsafe: async (sql: string) =>
        sql.includes('"SetLog"')
          ? [{ name: 'id' }, { name: 'userId' }, { name: 'deletedAtMs' }, { name: 'revisionMs' }]
          : [{ name: 'id' }],
      $executeRaw: async () => 0,
      $executeRawUnsafe: async (sql: string) => {
        if (sql.includes('"SetLog"')) throw new Error('database is locked');
        return 0;
      },
    } as unknown as PrismaClient;
    const errors: string[] = [];
    await expect(runStartupSchemaUpgrades(client, quiet, (m) => errors.push(m))).rejects.toThrow('database is locked');
    expect(errors).toEqual(['[schema] adding SetLog columns failed; not starting:']);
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

// SetLog.userId and the plan columns came in separate changes, so an install can update from a
// database with either, both or neither. Each must end with every SetLog column, its rows intact,
// and nothing left for `prisma db push` to change.
describe('SetLog columns from a database with the lifter column, the plan columns, both or neither', () => {
  const PLAN = ['targetReps', 'targetWeightLb', 'blockIndex', 'stepIndex', 'side'];
  let tmpDir: string;
  let template: string;

  beforeAll(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-setlog-cols-'));
    template = path.join(tmpDir, 'template.db');
    const url = `file:${template}`;
    runPrisma(['db', 'push', '--skip-generate'], { ...process.env, DATABASE_URL: url });
    const db = new PrismaClient({ datasources: { db: { url } } });
    await db.$executeRawUnsafe(`INSERT INTO "User" ("id", "name", "updatedAt") VALUES ('owner', 'Owner', 1000), ('partner', 'Partner', 1000)`);
    await db.$executeRawUnsafe(
      `INSERT INTO "Exercise" ("id", "name", "muscleGroup", "updatedAt") VALUES ('ex', 'Press', 'Chest', 1000)`
    );
    await db.$executeRawUnsafe(`INSERT INTO "WorkoutSession" ("id", "userId", "updatedAt") VALUES ('sess', 'owner', 1000)`);
    await db.$executeRawUnsafe(
      `INSERT INTO "SetLog" ("id", "sessionId", "exerciseId", "setNumber", "weightLb", "repsCompleted", "volumeLb", "updatedAt", "userId", "targetReps", "targetWeightLb", "blockIndex", "stepIndex", "side")
       VALUES ('set', 'sess', 'ex', 1, 50, 9, 450, 1000, 'partner', 10, 55, 1, 4, 2)`
    );
    await db.$disconnect();
  }, 60_000);

  afterAll(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  const cases: Array<[label: string, drop: string[], expected: Record<string, unknown>]> = [
    ['the plan columns only (no lifter)', ['userId'], { userId: null, targetReps: 10, stepIndex: 4 }],
    ['the lifter column only (no plan)', PLAN, { userId: 'partner', targetReps: null, stepIndex: null }],
    ['neither', ['userId', ...PLAN], { userId: null, targetReps: null, stepIndex: null }],
    // An earlier per-side build's database: the column and its values, but not the lighter reps added since.
    [
      'an earlier per-side build (no lighter reps)',
      ['assistedReps', 'assistedVolumeLb'],
      { userId: 'partner', targetReps: 10, stepIndex: 4, side: 2, assistedReps: null },
    ],
    ['the side column only', ['side'], { userId: 'partner', targetReps: 10, stepIndex: 4, side: null }],
    // Also a database an earlier per-side build already gave the column: its values stay.
    ['both', [], { userId: 'partner', targetReps: 10, stepIndex: 4, side: 2 }],
  ];

  it.each(cases)('from %s', async (label, drop, expected) => {
    const file = path.join(tmpDir, `${label.replace(/\W+/g, '-')}.db`);
    fs.copyFileSync(template, file);
    const url = `file:${file}`;
    const db = new PrismaClient({ datasources: { db: { url } } });
    try {
      for (const c of drop) await db.$executeRawUnsafe(`ALTER TABLE "SetLog" DROP COLUMN "${c}"`);
      const logged: string[] = [];
      await runStartupSchemaUpgrades(db, (m) => logged.push(m), () => {});
      const cols = (await db.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("SetLog")')).map((c) => c.name);
      expect(cols).toEqual(expect.arrayContaining(['userId', ...PLAN]));
      if (drop.length === 0) expect(logged.filter((m) => m.includes('SetLog'))).toEqual([]);
      // A different query text from any before the upgrade, so no statement prepared for the old columns is reused.
      const row = await db.setLog.findUniqueOrThrow({ where: { id: 'set' } });
      expect(row).toMatchObject({ weightLb: 50, repsCompleted: 9, ...expected });
      // Running it again changes nothing.
      const again: string[] = [];
      await runStartupSchemaUpgrades(db, (m) => again.push(m), () => {});
      expect(again.filter((m) => m.includes('SetLog'))).toEqual([]);
    } finally {
      await db.$disconnect();
    }
    expect(() =>
      runPrisma(['migrate', 'diff', '--from-url', url, '--to-schema-datamodel', 'prisma/schema.prisma', '--exit-code'])
    ).not.toThrow();
  }, 60_000);
});
