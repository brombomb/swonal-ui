import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ensureSetLogPlanColumns } from '../src/server/setPlan';
import { setPlanForStep } from '../src/client/src/utils/setPlan';
import { flattenTemplateBlocks } from '../src/client/src/hooks/useSwonalState';
import type { WorkoutBlock } from '../src/client/src/types';

const PLAN_COLUMNS = ['targetReps', 'targetWeightLb', 'blockIndex', 'stepIndex', 'side'];

describe('SetLog plan columns on an existing database', () => {
  let tempDir: string;
  let oldDb: PrismaClient;

  beforeAll(() => {
    // A copy of this file's seeded database with the plan columns dropped = a database from before them.
    const url = process.env.DATABASE_URL!;
    const src = url.slice('file:'.length);
    tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-setplan-'));
    const copy = path.join(tempDir, 'old.db');
    fs.copyFileSync(src, copy);
    oldDb = new PrismaClient({ datasources: { db: { url: `file:${copy}` } } });
  });

  afterAll(async () => {
    await oldDb.$disconnect();
    fs.rmSync(tempDir, { recursive: true, force: true });
  });

  async function columns(): Promise<string[]> {
    const rows = await oldDb.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("SetLog")');
    return rows.map((r) => r.name);
  }

  it('adds the columns once, keeps existing set logs unchanged, and leaves them null', async () => {
    // A set logged before the change (written while the columns still exist), then the columns go.
    const ex = await oldDb.exercise.findFirstOrThrow({ where: { deletedAt: null } });
    await oldDb.workoutSession.create({ data: { id: 'old-sess', userId: DEFAULT_USERS.USER_ONE_ID, totalVolume: 800 } });
    await oldDb.setLog.create({
      data: {
        id: 'old-set',
        sessionId: 'old-sess',
        exerciseId: ex.id,
        setNumber: 2,
        mode: 'eccentric',
        weightLb: 80,
        repsCompleted: 10,
        volumeLb: 800,
        rpe: 8,
      },
    });
    for (const col of PLAN_COLUMNS) {
      await oldDb.$executeRawUnsafe(`ALTER TABLE "SetLog" DROP COLUMN "${col}"`);
    }
    expect(await columns()).not.toContain('targetReps');
    const before = await oldDb.$queryRawUnsafe<Array<Record<string, unknown>>>(`SELECT * FROM "SetLog" WHERE id = 'old-set'`);

    expect(await ensureSetLogPlanColumns(oldDb)).toEqual(PLAN_COLUMNS);
    expect(await ensureSetLogPlanColumns(oldDb)).toEqual([]);
    expect(await columns()).toEqual(expect.arrayContaining(PLAN_COLUMNS));

    // A different query text than `before`, so no statement prepared for the old columns is reused.
    const after = await oldDb.$queryRawUnsafe<Array<Record<string, unknown>>>(`SELECT * FROM "SetLog" WHERE id = ?`, 'old-set');
    for (const [k, v] of Object.entries(before[0])) expect(after[0][k]).toEqual(v);
    for (const col of PLAN_COLUMNS) expect(after[0][col]).toBeNull();

    // The generated client reads the upgraded row.
    const row = await oldDb.setLog.findUniqueOrThrow({ where: { id: 'old-set' } });
    expect(row).toMatchObject({ weightLb: 80, repsCompleted: 10, mode: 'eccentric', rpe: 8, targetReps: null, stepIndex: null });
  });
});

describe('SetLog plan fields through the API and sync', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let exerciseId: string;
  const userId = DEFAULT_USERS.USER_ONE_ID;
  const sessionIds: string[] = [];

  async function newSession(): Promise<string> {
    const res = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId }),
    });
    expect(res.status).toBe(201);
    const s = (await res.json()) as { id: string };
    sessionIds.push(s.id);
    return s.id;
  }

  async function logSet(sessionId: string, extra: Record<string, unknown>) {
    const res = await fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, exerciseId, setNumber: 1, weightLb: 50, repsCompleted: 8, restSeconds: 0, ...extra }),
    });
    expect(res.status).toBe(201);
    return (await res.json()) as { setLog: Record<string, unknown> };
  }

  async function push(setLogs: Array<Record<string, unknown>>, sessionId: string) {
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-plan',
        sessions: [
          {
            id: sessionId,
            userId,
            templateId: null,
            startedAt: new Date(Date.now() - 600_000).toISOString(),
            completedAt: new Date().toISOString(),
            totalVolume: 0,
            updatedAtMs: Date.now(),
          },
        ],
        setLogs,
      }),
    });
    expect(res.status).toBe(200);
    return (await res.json()) as { acceptedCounts: Record<string, number> };
  }

  function syncSet(id: string, sessionId: string, extra: Record<string, unknown> = {}) {
    return {
      id,
      sessionId,
      exerciseId,
      setNumber: 1,
      mode: 'standard',
      modifierPct: 0,
      weightLb: 60,
      repsCompleted: 9,
      volumeLb: 540,
      timestamp: new Date().toISOString(),
      updatedAtMs: Date.now(),
      ...extra,
    };
  }

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    exerciseId = (await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } })).id;
  });

  afterAll(async () => {
    await prisma.setLog.deleteMany({ where: { sessionId: { in: sessionIds } } });
    await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds } } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('stores the plan sent with a routine set and returns it', async () => {
    const sid = await newSession();
    const { setLog } = await logSet(sid, { targetReps: 10, targetWeightLb: 55, blockIndex: 1, stepIndex: 4 });
    expect(setLog).toMatchObject({ targetReps: 10, targetWeightLb: 55, blockIndex: 1, stepIndex: 4 });
    const row = await prisma.setLog.findUniqueOrThrow({ where: { id: setLog.id as string } });
    expect(row).toMatchObject({ targetReps: 10, targetWeightLb: 55, blockIndex: 1, stepIndex: 4, repsCompleted: 8 });
  });

  it('a free-lift set (no plan fields, as old clients send) stores nulls', async () => {
    const sid = await newSession();
    const { setLog } = await logSet(sid, {});
    expect(setLog).toMatchObject({ targetReps: null, targetWeightLb: null, blockIndex: null, stepIndex: null });
    const explicitNull = await logSet(sid, { targetReps: null, targetWeightLb: null, blockIndex: null, stepIndex: null });
    expect(explicitNull.setLog.targetReps).toBeNull();
  });

  it('a bad plan value is stored as null instead of losing the set', async () => {
    const sid = await newSession();
    const { setLog } = await logSet(sid, { targetReps: -3, targetWeightLb: 'heavy', blockIndex: 1.5, stepIndex: 2 });
    expect(setLog).toMatchObject({ targetReps: null, targetWeightLb: null, blockIndex: null, stepIndex: 2, repsCompleted: 8 });
  });

  it('sync push keeps the plan, pull and restore-bundle return it, and an old payload without it is accepted', async () => {
    const sid = `plan-sync-sess-${Date.now()}`;
    sessionIds.push(sid);
    const withPlan = `plan-sync-set-a-${Date.now()}`;
    const withoutPlan = `plan-sync-set-b-${Date.now()}`;
    const pushed = await push(
      [
        syncSet(withPlan, sid, { targetReps: 12, targetWeightLb: 62.5, blockIndex: 0, stepIndex: 3 }),
        syncSet(withoutPlan, sid),
      ],
      sid
    );
    expect(pushed.acceptedCounts.setLogs).toBe(2);

    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: withPlan } })).toMatchObject({
      targetReps: 12,
      targetWeightLb: 62.5,
      blockIndex: 0,
      stepIndex: 3,
    });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: withoutPlan } })).toMatchObject({
      targetReps: null,
      targetWeightLb: null,
      blockIndex: null,
      stepIndex: null,
    });

    type Wire = { setLogs: Array<Record<string, unknown>> };
    const pull = (await (await fetch(`${baseUrl}/api/sync/pull`)).json()) as Wire;
    expect(pull.setLogs.find((l) => l.id === withPlan)).toMatchObject({
      targetReps: 12,
      targetWeightLb: 62.5,
      blockIndex: 0,
      stepIndex: 3,
    });
    expect(pull.setLogs.find((l) => l.id === withoutPlan)).toMatchObject({ targetReps: null, stepIndex: null });

    const bundle = (await (await fetch(`${baseUrl}/api/sync/restore-bundle`, { method: 'POST' })).json()) as Wire;
    expect(bundle.setLogs.find((l) => l.id === withPlan)).toMatchObject({ targetReps: 12, stepIndex: 3 });
  });

  // SetLog.userId (the set's own lifter) and the plan arrived in separate changes; a set carries both.
  const partnerId = DEFAULT_USERS.USER_TWO_ID;
  const bothPlan = { targetReps: 10, targetWeightLb: 55, blockIndex: 1, stepIndex: 4 };

  it("a work-in partner's routine set stores both its lifter and its plan", async () => {
    const sid = await newSession();
    const { setLog } = await logSet(sid, { userId: partnerId, ...bothPlan });
    expect(setLog).toMatchObject({ userId: partnerId, ...bothPlan });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: setLog.id as string } })).toMatchObject({
      userId: partnerId,
      ...bothPlan,
    });
  });

  it('a pushed set with both a lifter and a plan round-trips through pull and restore-bundle', async () => {
    const sid = `lifter-plan-sess-${Date.now()}`;
    sessionIds.push(sid);
    const setId = `lifter-plan-set-${Date.now()}`;
    expect((await push([syncSet(setId, sid, { userId: partnerId, ...bothPlan })], sid)).acceptedCounts.setLogs).toBe(1);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: setId } })).toMatchObject({ userId: partnerId, ...bothPlan });

    type Wire = { setLogs: Array<Record<string, unknown>> };
    const pull = (await (await fetch(`${baseUrl}/api/sync/pull`)).json()) as Wire;
    expect(pull.setLogs.find((l) => l.id === setId)).toMatchObject({ userId: partnerId, ...bothPlan });
    const bundle = (await (await fetch(`${baseUrl}/api/sync/restore-bundle`, { method: 'POST' })).json()) as Wire;
    expect(bundle.setLogs.find((l) => l.id === setId)).toMatchObject({ userId: partnerId, ...bothPlan });
  });

  it('a set first pushed with a plan but no lifter takes the lifter from a later push and keeps its plan', async () => {
    const sid = `plan-then-lifter-sess-${Date.now()}`;
    sessionIds.push(sid);
    const setId = `plan-then-lifter-set-${Date.now()}`;
    // A kiosk with the plan change but not the lifter change pushes no userId.
    await push([syncSet(setId, sid, bothPlan)], sid);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: setId } })).toMatchObject({ userId: null, ...bothPlan });
    // After it updates, a push of the same set names the lifter (a kiosk with only the lifter change
    // would send no plan keys): the stored lifter is filled in and the plan stays.
    await push([syncSet(setId, sid, { userId: partnerId })], sid);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: setId } })).toMatchObject({ userId: partnerId, ...bothPlan });
  });
});

describe('setPlanForStep (web kiosk)', () => {
  const blocks: WorkoutBlock[] = [
    {
      blockType: 'STRAIGHT_SET',
      restSeconds: 60,
      items: [{ exerciseId: 'a', sets: 2, targetReps: 10, mode: 'standard', modifierPct: 0, targetWeightLb: 40 }],
    },
    {
      blockType: 'SUPERSET',
      restSeconds: 45,
      items: [
        { exerciseId: 'b', sets: 2, targetReps: 8, mode: 'standard', modifierPct: 0, targetWeightLb: 55 },
        { exerciseId: 'c', sets: 2, targetReps: 12, mode: 'standard', modifierPct: 0, targetWeightLb: 30 },
      ],
    },
  ] as WorkoutBlock[];

  it('takes the target, block and flattened step position from the current step', () => {
    const steps = flattenTemplateBlocks(blocks);
    // a1 a2 | b1 c1 b2 c2: the 4th step (index 3) is the superset's first "c".
    expect(setPlanForStep(steps[3], 'c')).toEqual({ targetReps: 12, targetWeightLb: 30, blockIndex: 1, stepIndex: 3, side: null });
    expect(setPlanForStep(steps[0], 'a')).toEqual({ targetReps: 10, targetWeightLb: 40, blockIndex: 0, stepIndex: 0, side: null });
  });

  it('has no plan in a free lift or for another exercise than the step', () => {
    const empty = { targetReps: null, targetWeightLb: null, blockIndex: null, stepIndex: null, side: null };
    expect(setPlanForStep(null, 'a')).toEqual(empty);
    expect(setPlanForStep(flattenTemplateBlocks(blocks)[0], 'b')).toEqual(empty);
  });

  it('has no planned weight for an AUTO step, whose weight depends on the lifter', () => {
    const steps = flattenTemplateBlocks([
      {
        blockType: 'STRAIGHT_SET',
        restSeconds: 60,
        items: [
          { exerciseId: 'a', sets: 1, targetReps: 10, mode: 'standard', modifierPct: 0, targetWeightLb: 45, autoWeight: true },
          { exerciseId: 'b', sets: 1, targetReps: 8, mode: 'standard', modifierPct: 0, targetWeightLb: 50, autoWeight: false },
        ],
      },
    ] as WorkoutBlock[]);
    expect(setPlanForStep(steps[0], 'a')).toEqual({ targetReps: 10, targetWeightLb: null, blockIndex: 0, stepIndex: 0, side: null });
    expect(setPlanForStep(steps[1], 'b')).toEqual({ targetReps: 8, targetWeightLb: 50, blockIndex: 0, stepIndex: 1, side: null });
  });
});
