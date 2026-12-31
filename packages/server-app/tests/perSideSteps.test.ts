import fs from 'fs';
import path from 'path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import {
  flattenPlanSteps,
  getWorkoutHistory,
  MAX_PLAN_STEPS,
  matchSetsToPlan,
  oneSideLookup as serverOneSideLookup,
  planStepsForSession,
  setOfRows,
  SWITCH_SIDES_REST_SECONDS as SERVER_SWITCH_REST,
} from '../src/server/services/workoutHistory';
import { computeOverloadSuggestion } from '../src/server/services/overloadSuggestion';
import { loggedSetCount } from '../src/server/setPlan';
import { WorkoutItemSchema } from '../src/server/mcp/mcpServer';
import { requiresProgramTargets } from '../src/routineCompatibility';
import { flattenTemplateBlocks } from '../src/client/src/hooks/useSwonalState';
import {
  freeLiftSetSide,
  isSideSwitch,
  itemIsPerSide,
  loggedSetCount as webLoggedSetCount,
  offersSidesPick,
  oneSideLookup,
  otherSide,
  perSideToStore,
  routineSetLine,
  switchSidesHint,
  SWITCH_SIDES_REST_SECONDS as WEB_SWITCH_REST,
  upNextSideSuffix,
} from '../src/client/src/utils/perSide';
import { setPlanForStep } from '../src/client/src/utils/setPlan';
import type { Exercise, RoutineStep, WorkoutBlock } from '../src/client/src/types';

/** The fixture all three step flatteners (kiosk, web, server) are checked against. */
interface Fixture {
  switchSidesRestSeconds: number;
  exercises: Array<{ id: string; sides: string | null; unilateral: boolean }>;
  cases: Array<{
    name: string;
    /** Has a program's own fields (requiresProgramTargets): the web starts it only where they can be played. */
    trainerOnly?: boolean;
    blocks: unknown[];
    steps: Array<{
      blockIndex: number;
      exerciseId: string;
      setNumber: number;
      totalSetsInItem: number;
      side: 1 | 2 | null;
      targetReps: number;
      restSeconds: number;
    }>;
  }>;
  /** The routine builder's per-side pick, shared with the kiosk. */
  builderPicks: Array<{
    name: string;
    oneSide: boolean;
    item: { perSide?: boolean; targetSeconds?: number; programLoadPct?: number };
    offered: boolean;
    bothSides: boolean;
    afterTap: boolean | null;
  }>;
  /** A lifter's latest sets of one exercise and what the +5 lb rule reads from them, shared with the kiosk. */
  overloadSets: Array<{
    name: string;
    newestFirst: Array<{ side: number | null; reps: number }>;
    lastReps: number;
    ready: boolean;
  }>;
}

const fixture = JSON.parse(
  fs.readFileSync(path.resolve(__dirname, '../../catalog/fixtures/per-side-steps.json'), 'utf8')
) as Fixture;

const compared = (s: {
  stepIndex: number;
  blockIndex: number;
  exerciseId: string;
  setNumber: number;
  totalSetsInItem: number;
  side?: 1 | 2 | null;
  targetReps: number | null;
  restSeconds: number | null;
}) => ({
  stepIndex: s.stepIndex,
  blockIndex: s.blockIndex,
  exerciseId: s.exerciseId,
  setNumber: s.setNumber,
  totalSetsInItem: s.totalSetsInItem,
  side: s.side ?? null,
  targetReps: s.targetReps,
  restSeconds: s.restSeconds,
});

const expectedSteps = (c: Fixture['cases'][number]) => c.steps.map((s, i) => compared({ stepIndex: i, ...s }));
const webExercises = fixture.exercises.map(
  (e) => ({ id: e.id, unilateral: e.unilateral, ...(e.sides ? { sides: e.sides } : {}) }) as unknown as Exercise
);

describe('per-side step expansion (shared fixture)', () => {
  it('uses the same switch rest as the kiosk and the fixture', () => {
    expect(WEB_SWITCH_REST).toBe(fixture.switchSidesRestSeconds);
    expect(SERVER_SWITCH_REST).toBe(fixture.switchSidesRestSeconds);
  });

  for (const c of fixture.cases) {
    it(`web flattenTemplateBlocks: ${c.name}`, () => {
      const steps = flattenTemplateBlocks(c.blocks as WorkoutBlock[], oneSideLookup(webExercises));
      expect(requiresProgramTargets(c.blocks)).toBe(c.trainerOnly === true);
      expect(steps.map(compared)).toEqual(expectedSteps(c));
    });
    it(`server flattenPlanSteps: ${c.name}`, () => {
      const steps = flattenPlanSteps(c.blocks, serverOneSideLookup(fixture.exercises));
      expect(steps.map(compared)).toEqual(expectedSteps(c));
    });
  }

  it('without a lookup, only an item marked perSide: true is split (as before for every other routine)', () => {
    const blocks = fixture.cases[3].blocks;
    expect(flattenPlanSteps(blocks).map((s) => s.side)).toEqual([null, 1, 2, null, null]);
    expect(flattenTemplateBlocks(blocks as WorkoutBlock[]).map((s) => s.side)).toEqual([null, 1, 2, null, null]);
  });

  it('counts both sides against the step limit, before expanding', () => {
    const block = (sets: number) => [
      { blockType: 'STRAIGHT_SET', restSeconds: 60, items: [{ exerciseId: 'p', sets, targetReps: 10, perSide: true }] },
    ];
    expect(flattenPlanSteps(block(MAX_PLAN_STEPS / 2))).toHaveLength(MAX_PLAN_STEPS);
    expect(() => flattenPlanSteps(block(MAX_PLAN_STEPS / 2 + 1))).toThrow(RangeError);
    // Expanded first, this one would run out of memory.
    expect(() => flattenPlanSteps(block(1_000_000_000))).toThrow(RangeError);
  });
});

describe('per-side web helpers', () => {
  const pallof = { sides: 'one-side', unilateral: true } as Pick<Exercise, 'sides' | 'unilateral'>;
  const deadBug = { sides: 'alternating', unilateral: true } as Pick<Exercise, 'sides' | 'unilateral'>;
  const rdlNoSides = { unilateral: true } as Pick<Exercise, 'sides' | 'unilateral'>;
  const row = { sides: 'together', unilateral: false } as Pick<Exercise, 'sides' | 'unilateral'>;

  it('decides per side from the item, else the exercise', () => {
    const isOneSide = (id: string) => id === 'p';
    expect(itemIsPerSide({ exerciseId: 'p' }, isOneSide)).toBe(true);
    expect(itemIsPerSide({ exerciseId: 'p', perSide: null }, isOneSide)).toBe(true);
    expect(itemIsPerSide({ exerciseId: 'p', perSide: false }, isOneSide)).toBe(false);
    expect(itemIsPerSide({ exerciseId: 'r', perSide: true }, isOneSide)).toBe(true);
    expect(itemIsPerSide({ exerciseId: 'r' }, isOneSide)).toBe(false);
  });

  it('the builder stores perSide only when it differs from the exercise', () => {
    expect(perSideToStore(true, pallof)).toBeNull();
    expect(perSideToStore(false, pallof)).toBe(false);
    expect(perSideToStore(true, rdlNoSides)).toBeNull();
    expect(perSideToStore(true, row)).toBe(true);
    expect(perSideToStore(false, row)).toBeNull();
  });

  for (const c of fixture.builderPicks) {
    it(`builder pick: ${c.name}`, () => {
      const ex = c.oneSide ? pallof : row;
      const item = { exerciseId: 'x', ...c.item };
      expect(offersSidesPick(item, ex)).toBe(c.offered);
      const both = itemIsPerSide(item, () => c.oneSide);
      expect(both).toBe(c.bothSides);
      const stored = perSideToStore(!both, ex, item);
      expect(stored).toBe(c.afterTap);
      // What is stored is what the pill then shows.
      expect(itemIsPerSide({ ...item, perSide: stored }, () => c.oneSide)).toBe(!both);
    });
  }

  it('labels the set line and Up next with the side', () => {
    const step = { setNumber: 1, totalSetsInItem: 2, targetReps: 10 };
    expect(routineSetLine({ ...step, side: 1 })).toBe('Set 1 of 2 • Side 1 of 2 • Target 10 reps');
    expect(routineSetLine({ ...step, side: 2 })).toBe('Set 1 of 2 • Side 2 of 2 • Target 10 reps');
    expect(routineSetLine({ ...step, side: null })).toBe('Set 1 of 2 • Target 10 reps');
    expect(routineSetLine(step)).toBe('Set 1 of 2 • Target 10 reps');
    // A per-side step names its side, not #189's sides wording; any other step keeps that wording.
    expect(routineSetLine({ ...step, side: 1 }, 'one-side')).toBe('Set 1 of 2 • Side 1 of 2 • Target 10 reps');
    expect(routineSetLine({ ...step, side: null }, 'one-side')).toBe('Set 1 of 2 • Target 10 reps · one side');
    expect(routineSetLine({ ...step, targetReps: 12 }, 'alternating')).toBe('Set 1 of 2 • Target 12 reps (6 per side)');
    // Timed sets: seconds alone, or with the reps
    expect(routineSetLine({ ...step, targetReps: 1, targetSeconds: 30, side: 1 })).toBe('Set 1 of 2 • Side 1 of 2 • Target 30 sec');
    expect(routineSetLine({ ...step, targetReps: 8, targetSeconds: 30 }, 'alternating')).toBe('Set 1 of 2 • Target 8 reps (4 per side) 30 sec');
    expect(upNextSideSuffix({ side: 2 })).toBe(' • Side 2');
    expect(upNextSideSuffix({ side: null })).toBe('');
    expect(upNextSideSuffix(null)).toBe('');
  });

  it('a side switch is side 1 -> side 2 of the same set, nothing else', () => {
    const steps = flattenTemplateBlocks(fixture.cases[1].blocks as WorkoutBlock[], oneSideLookup(webExercises));
    // row1, pallof1 s1, pallof1 s2, row2, pallof2 s1, pallof2 s2
    expect(isSideSwitch(steps[1], steps[2])).toBe(true);
    expect(isSideSwitch(steps[4], steps[5])).toBe(true);
    expect(isSideSwitch(steps[0], steps[1])).toBe(false);
    expect(isSideSwitch(steps[2], steps[3])).toBe(false);
    expect(isSideSwitch(steps[2], steps[1])).toBe(false);
    expect(isSideSwitch(null, steps[2])).toBe(false);
  });

  it('prompts to switch sides only while the switch runs, and to turn the weight off first', () => {
    expect(switchSidesHint({ side: 2 }, 8, false)).toBe('Switch sides');
    expect(switchSidesHint({ side: 2 }, 8, true)).toBe('Turn the weight off, then switch sides');
    expect(switchSidesHint({ side: 2 }, 0, true)).toBeNull();
    expect(switchSidesHint({ side: 1 }, 8, false)).toBeNull();
    expect(switchSidesHint(null, 8, false)).toBeNull();
  });

  it('the Free Lift side tag applies to one-side moves only and flips', () => {
    expect(freeLiftSetSide(pallof, 1)).toBe(1);
    expect(freeLiftSetSide(rdlNoSides, 2)).toBe(2);
    expect(freeLiftSetSide(deadBug, 1)).toBeNull();
    expect(freeLiftSetSide(row, 1)).toBeNull();
    expect(freeLiftSetSide(null, 1)).toBeNull();
    expect(otherSide(1)).toBe(2);
    expect(otherSide(2)).toBe(1);
  });

  it('the set plan carries the step side, and the Free Lift tag in a free lift', () => {
    const steps = flattenTemplateBlocks(fixture.cases[0].blocks as WorkoutBlock[], oneSideLookup(webExercises));
    expect(setPlanForStep(steps[1], 'ex-pallof')).toEqual({
      targetReps: 10,
      targetWeightLb: 20,
      blockIndex: 0,
      stepIndex: 1,
      side: 2,
    });
    expect(setPlanForStep(null, 'ex-pallof', 2)).toEqual({
      targetReps: null,
      targetWeightLb: null,
      blockIndex: null,
      stepIndex: null,
      side: 2,
    });
    // A set of another exercise than the step's has no plan, side included.
    expect(setPlanForStep(steps[0], 'ex-row', 1).side).toBeNull();
  });
});

describe('matching per-side sets to the plan', () => {
  const blocks = fixture.cases[1].blocks; // row1, pallof1 s1, pallof1 s2, row2, pallof2 s1, pallof2 s2
  const isOneSide = serverOneSideLookup(fixture.exercises);

  it("pairs each side with its own step, by stepIndex or by side when there is none", () => {
    const steps = flattenPlanSteps(blocks, isOneSide);
    const byIndex = matchSetsToPlan(
      [
        { id: 'a', exerciseId: 'ex-pallof', setNumber: 1, stepIndex: 2, side: 2 },
        { id: 'b', exerciseId: 'ex-pallof', setNumber: 1, stepIndex: 1, side: 1 },
      ],
      steps
    );
    expect(byIndex.get('a')?.stepIndex).toBe(2);
    expect(byIndex.get('b')?.stepIndex).toBe(1);
    // No stepIndex (e.g. a phone log without plan fields): the side picks the step.
    const bySide = matchSetsToPlan([{ id: 'c', exerciseId: 'ex-pallof', setNumber: 2, side: 2 }], steps);
    expect(bySide.get('c')?.stepIndex).toBe(5);
    // A stepIndex whose side disagrees with the set's is not trusted.
    const wrong = matchSetsToPlan([{ id: 'd', exerciseId: 'ex-pallof', setNumber: 1, stepIndex: 1, side: 2 }], steps);
    expect(wrong.get('d')?.stepIndex).toBe(2);
  });

  it('reads a session by the plan its sets were logged against', () => {
    // Per-side sets: the per-side plan.
    const perSide = planStepsForSession(blocks, isOneSide, [
      { exerciseId: 'ex-row', setNumber: 1, stepIndex: 0, side: null },
      { exerciseId: 'ex-pallof', setNumber: 1, stepIndex: 1, side: 1 },
    ]);
    expect(perSide).toHaveLength(6);
    // An older session (row1, pallof1, row2, pallof2 at steps 0-3, no sides): the plan without sides.
    const legacySets = [
      { exerciseId: 'ex-row', setNumber: 1, stepIndex: 0 },
      { exerciseId: 'ex-pallof', setNumber: 1, stepIndex: 1 },
      { exerciseId: 'ex-row', setNumber: 2, stepIndex: 2 },
      { exerciseId: 'ex-pallof', setNumber: 2, stepIndex: 3 },
    ];
    const legacy = planStepsForSession(blocks, isOneSide, legacySets);
    expect(legacy).toHaveLength(4);
    expect(legacy.every((s) => s.side === null)).toBe(true);
    // No stored stepIndex at all: the per-side plan (a tie).
    expect(planStepsForSession(blocks, isOneSide, [{ exerciseId: 'ex-row', setNumber: 1 }])).toHaveLength(6);
  });
});

describe('per-side sets through the API, sync, history and MCP', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let pallofId: string;
  let rowId: string;
  let userId: string;
  const sessionIds: string[] = [];
  const templateIds: string[] = [];

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    pallofId = (await prisma.exercise.findFirstOrThrow({ where: { name: 'Pallof Press', deletedAt: null } })).id;
    rowId = (await prisma.exercise.findFirstOrThrow({ where: { name: 'Bench Press', deletedAt: null } })).id;
    userId = (await prisma.user.create({ data: { name: 'Per Side', weightUnit: 'LB' } })).id;
  });

  afterAll(async () => {
    await prisma.setLog.deleteMany({ where: { sessionId: { in: sessionIds } } });
    await prisma.workoutSession.deleteMany({ where: { userId } });
    await prisma.workoutTemplate.deleteMany({ where: { id: { in: templateIds } } });
    await prisma.user.deleteMany({ where: { id: userId } });
    await srv.close();
    await prisma.$disconnect();
  });

  async function newSession(templateId?: string): Promise<string> {
    const res = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, ...(templateId ? { templateId } : {}) }),
    });
    expect(res.status).toBe(201);
    const s = (await res.json()) as { id: string };
    sessionIds.push(s.id);
    return s.id;
  }

  async function logSet(sessionId: string, body: Record<string, unknown>) {
    const res = await fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, exerciseId: pallofId, setNumber: 1, weightLb: 20, repsCompleted: 10, restSeconds: 0, ...body }),
    });
    expect(res.status).toBe(201);
    return ((await res.json()) as { setLog: Record<string, unknown> }).setLog;
  }

  it('stores a set side from a client (1 or 2) and drops anything else to null, keeping the set', async () => {
    const sid = await newSession();
    expect(await logSet(sid, { side: 1 })).toMatchObject({ side: 1 });
    expect(await logSet(sid, { side: 2, stepIndex: 3 })).toMatchObject({ side: 2, stepIndex: 3 });
    expect(await logSet(sid, { side: 3 })).toMatchObject({ side: null, repsCompleted: 10 });
    expect(await logSet(sid, { side: 'left' })).toMatchObject({ side: null });
    // An older client sends no side.
    expect(await logSet(sid, {})).toMatchObject({ side: null });
  });

  it('sync push keeps the side, pull and restore-bundle return it, and an older push without it stores null', async () => {
    const sid = `side-sync-sess-${Date.now()}`;
    sessionIds.push(sid);
    const set = (id: string, extra: Record<string, unknown>) => ({
      id,
      sessionId: sid,
      exerciseId: pallofId,
      setNumber: 1,
      mode: 'standard',
      modifierPct: 0,
      weightLb: 20,
      repsCompleted: 10,
      volumeLb: 200,
      timestamp: new Date().toISOString(),
      updatedAtMs: Date.now(),
      ...extra,
    });
    const ids = { s1: `${sid}-1`, s2: `${sid}-2`, old: `${sid}-old`, bad: `${sid}-bad` };
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-side',
        sessions: [
          {
            id: sid,
            userId,
            templateId: null,
            startedAt: new Date(Date.now() - 600_000).toISOString(),
            completedAt: new Date().toISOString(),
            totalVolume: 0,
            updatedAtMs: Date.now(),
          },
        ],
        setLogs: [
          set(ids.s1, { side: 1, stepIndex: 0 }),
          set(ids.s2, { side: 2, stepIndex: 1 }),
          set(ids.old, {}),
          set(ids.bad, { side: 0 }),
        ],
      }),
    });
    expect(res.status).toBe(200);
    expect(((await res.json()) as { acceptedCounts: { setLogs: number } }).acceptedCounts.setLogs).toBe(4);
    const stored = await prisma.setLog.findMany({ where: { sessionId: sid } });
    const sideOf = (id: string) => stored.find((r) => r.id === id)?.side;
    expect([sideOf(ids.s1), sideOf(ids.s2), sideOf(ids.old), sideOf(ids.bad)]).toEqual([1, 2, null, null]);

    type Wire = { setLogs: Array<Record<string, unknown>> };
    const pull = (await (await fetch(`${baseUrl}/api/sync/pull`)).json()) as Wire;
    expect(pull.setLogs.find((l) => l.id === ids.s2)).toMatchObject({ side: 2, stepIndex: 1 });
    expect(pull.setLogs.find((l) => l.id === ids.old)).toMatchObject({ side: null });
    const bundle = (await (await fetch(`${baseUrl}/api/sync/restore-bundle`, { method: 'POST' })).json()) as Wire;
    expect(bundle.setLogs.find((l) => l.id === ids.s1)).toMatchObject({ side: 1 });

    // An older kiosk's later edit of a set doesn't know its side: the reps change, the side stays.
    const edited = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-old-side',
        setLogs: [set(ids.s1, { repsCompleted: 7, volumeLb: 140, revisionMs: Date.now() + 1000 })],
      }),
    });
    expect(edited.status).toBe(200);
    expect(await prisma.setLog.findUnique({ where: { id: ids.s1 } })).toMatchObject({ repsCompleted: 7, side: 1 });
  });

  it('get_workout_history shows each side and pairs it with its per-side step; an older session still matches', async () => {
    const blocks = [
      {
        blockType: 'SUPERSET',
        restSeconds: 75,
        items: [
          { exerciseId: pallofId, sets: 1, targetReps: 10, mode: 'standard', modifierPct: 0, targetWeightLb: 20 },
          { exerciseId: rowId, sets: 1, targetReps: 12, mode: 'standard', modifierPct: 0, targetWeightLb: 40 },
        ],
      },
    ];
    const t = await prisma.workoutTemplate.create({
      data: { userId, name: 'Per-side routine', blocksJson: JSON.stringify(blocks), updatedAt: new Date(Date.UTC(2026, 0, 1)) },
    });
    templateIds.push(t.id);
    const at = (min: number) => new Date(Date.UTC(2026, 10, 2, 17, min));
    // Logged with sides: Pallof side 1 (step 0), Pallof side 2 (step 1), row (step 2).
    const current = await prisma.workoutSession.create({
      data: {
        userId,
        templateId: t.id,
        startedAt: at(0),
        completedAt: at(30),
        setLogs: {
          create: [
            { exerciseId: rowId, setNumber: 1, weightLb: 40, repsCompleted: 12, volumeLb: 480, stepIndex: 2, timestamp: at(8) },
            { exerciseId: pallofId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200, stepIndex: 0, side: 1, timestamp: at(5) },
            { exerciseId: pallofId, setNumber: 1, weightLb: 20, repsCompleted: 11, volumeLb: 220, stepIndex: 1, side: 2, timestamp: at(6) },
          ],
        },
      },
    });
    // Logged a day earlier, before sides: Pallof (step 0), row (step 1), no side.
    const older = await prisma.workoutSession.create({
      data: {
        userId,
        templateId: t.id,
        startedAt: at(-24 * 60),
        completedAt: at(-24 * 60 + 30),
        setLogs: {
          create: [
            { exerciseId: rowId, setNumber: 1, weightLb: 40, repsCompleted: 12, volumeLb: 480, stepIndex: 1, timestamp: at(-24 * 60 + 8) },
            { exerciseId: pallofId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200, stepIndex: 0, timestamp: at(-24 * 60 + 5) },
          ],
        },
      },
    });
    sessionIds.push(current.id, older.id);

    const h = await getWorkoutHistory({ userId, limit: 5 });
    expect(h.notes.sides).toMatch(/side \(1 or 2\)/);
    const now = h.sessions.find((s) => s.id === current.id)!;
    const pallof = now.exercises.find((e) => e.name === 'Pallof Press')!;
    expect(pallof.sets).toEqual([
      expect.objectContaining({ set: 1, side: 1, reps: 10, targetReps: 10 }),
      expect.objectContaining({ set: 1, side: 2, reps: 11, targetReps: 10 }),
    ]);
    // The two sides are one set wherever sets are counted.
    expect([pallof.setsDone, pallof.setsPlanned]).toEqual([1, 1]);
    expect([now.effort.setsDone, now.effort.setsPlanned]).toEqual([2, 2]);
    expect(now.effort.repsVsTarget).toMatchObject({ compared: 2, hit: 2, short: 0, over: 1 });
    expect(now.effortSummary).toMatch(/hit target reps on 2\/2 sets/i);
    expect(now.effortSummary).toContain('2/2 planned sets done');
    expect(now.effort.unplannedSets).toBe(0);
    expect(now.exercises.find((e) => e.name === 'Bench Press')!.sets[0]).not.toHaveProperty('side');

    const before = h.sessions.find((s) => s.id === older.id)!;
    expect(before.effort.setsPlanned).toBe(2);
    expect(before.effort.unplannedSets).toBe(0);
    const oldPallof = before.exercises.find((e) => e.name === 'Pallof Press')!;
    expect(oldPallof.sets[0]).toMatchObject({ set: 1, reps: 10, targetReps: 10 });
    expect(oldPallof.sets[0]).not.toHaveProperty('side');
  });

  it('pairs the two sides of the same set, not any two sides', () => {
    const row = (id: string, side: number | null, setNumber: number, exerciseId = 'a') => ({ id, side, setNumber, exerciseId });
    const rows = [row('a1', 1, 1), row('b1', 1, 1, 'b'), row('a2', 2, 1), row('c', null, 1, 'c'), row('b2', 2, 1, 'b'), row('a3', 1, 2)];
    expect(Object.fromEntries(setOfRows(rows))).toEqual({ a1: 'a1', a2: 'a1', b1: 'b1', b2: 'b1', c: 'c', a3: 'a3' });
  });

  it('keeps sides left over by skipping steps of a routine apart', () => {
    const row = (side: number, setNumber: number, blockIndex: number | null) => ({
      id: `${side}-${setNumber}`, side, setNumber, blockIndex, exerciseId: 'a',
    });
    const paired = (rows: ReturnType<typeof row>[]) => new Set(setOfRows(rows).values()).size === 1;
    expect(paired([row(1, 1, 0), row(2, 2, 0)])).toBe(false);
    expect(paired([row(1, 1, 0), row(2, 1, 1)])).toBe(false);
    expect(paired([row(1, 1, 0), row(2, 1, null)])).toBe(false);
    expect(paired([row(1, 1, 0), row(2, 1, 0)])).toBe(true);
    // Free Lift pairs by order.
    expect(paired([row(1, 1, null), row(2, 2, null)])).toBe(true);
    const lifted = (side: number, setNumber: number) => ({ weightLb: 20, repsCompleted: 12, side, setNumber, blockIndex: 0, sessionId: 's' });
    expect(computeOverloadSuggestion([lifted(2, 2), lifted(1, 1)], null).ready).toBe(false);
    expect(computeOverloadSuggestion([lifted(2, 1), lifted(1, 1)], null).ready).toBe(true);
  });

  it('an extra Side 1 never takes the Side 2 step', () => {
    const steps = flattenPlanSteps([{ items: [{ exerciseId: 'a', sets: 1, targetReps: 10, perSide: true }] }]);
    const log = (id: string, side: number, stepIndex: number) => ({ id, exerciseId: 'a', setNumber: 1, side, stepIndex });
    const matched = matchSetsToPlan([log('x', 1, 0), log('redo', 1, 0), log('y', 2, 1)], steps);
    expect([matched.get('x')?.stepIndex, matched.get('redo'), matched.get('y')?.stepIndex]).toEqual([0, undefined, 1]);
  });

  it('never pairs a lone side with one of another exercise, lifter or workout', () => {
    const row = (side: number, exerciseId: string, userId = 'u', sessionId = 's') => ({ side, exerciseId, userId, sessionId });
    for (const count of [loggedSetCount, webLoggedSetCount]) {
      expect(count([row(1, 'a'), row(2, 'b')])).toBe(2);
      expect(count([row(1, 'a'), row(2, 'a', 'v')])).toBe(2);
      expect(count([row(1, 'a'), row(2, 'a', 'u', 't')])).toBe(2);
      expect(count([row(1, 'a'), row(1, 'b'), row(2, 'b'), row(2, 'a')])).toBe(2);
    }
  });

  it('counts two sides as one set, and suggests more weight by the weaker side', () => {
    const set = (side: number | null, repsCompleted: number, weightLb = 30) => ({ side, repsCompleted, weightLb, sessionId: 's' });
    expect(loggedSetCount([set(1, 10), set(2, 10), set(null, 10), set(1, 10)])).toBe(3);
    expect(webLoggedSetCount([set(1, 10), set(2, 10), set(null, 10), set(1, 10)])).toBe(3);
    const ready = (newestFirst: Array<ReturnType<typeof set>>) => computeOverloadSuggestion(newestFirst, null);
    // One set of 8 + 8 is one set, not two strong ones.
    expect(ready([set(2, 8), set(1, 8)]).ready).toBe(false);
    expect(ready([set(2, 8), set(1, 8), set(2, 9), set(1, 8)]).ready).toBe(true);
    // The weaker side decides, whichever it was.
    expect(ready([set(2, 12), set(1, 6)])).toMatchObject({ ready: false, lastReps: 6 });
    expect(ready([set(2, 6), set(1, 12)])).toMatchObject({ ready: false, lastReps: 6 });
    expect(ready([set(2, 12), set(1, 10)]).ready).toBe(true);
    // Side 2 still to come: the last weight, no bump yet.
    expect(ready([set(1, 12)])).toMatchObject({ ready: false, recommendedWeightLb: 30 });
    // Sets without a side as before.
    expect(ready([set(null, 8), set(null, 8)]).ready).toBe(true);
  });

  for (const c of fixture.overloadSets) {
    it(`+5 lb rule: ${c.name}`, () => {
      const sets = c.newestFirst.map((s) => ({ side: s.side, repsCompleted: s.reps, weightLb: 30, sessionId: 's' }));
      expect(computeOverloadSuggestion(sets, null)).toMatchObject({ lastReps: c.lastReps, ready: c.ready });
    });
  }

  it('GET /api/overload reads enough sets to pair sides lifted Side 2 first', async () => {
    const sid = await newSession();
    // Two weak sets (Side 2, then Side 1), then a strong Side 2 whose Side 1 is still to come.
    for (const [side, repsCompleted] of [[2, 5], [1, 5], [2, 5], [1, 5], [2, 12]]) {
      await logSet(sid, { side, repsCompleted, weightLb: 30 });
      await new Promise((r) => setTimeout(r, 5));
    }
    const res = await fetch(`${baseUrl}/api/overload/${userId}/${pallofId}`);
    expect(await res.json()).toMatchObject({ lastReps: 12, ready: false });
  });

  it('get_workout_history counts a lone side of two moves as two sets, as their rows do', async () => {
    const sid = await newSession();
    await logSet(sid, { side: 1 });
    await logSet(sid, { side: 2, exerciseId: rowId });
    const h = await getWorkoutHistory({ userId, limit: 50 });
    const session = h.sessions.find((s) => s.id === sid)!;
    expect(session.exercises.map((e) => e.setsDone)).toEqual([1, 1]);
    expect(session.effort.setsDone).toBe(2);
  });

  it('exports give the side: a last CSV column, and a JSON field on per-side sets only', async () => {
    const sid = await newSession();
    await logSet(sid, { side: 1 });
    await logSet(sid, {});
    const csv = (await (await fetch(`${baseUrl}/api/export/sessions.csv?userId=${userId}`)).text()).split('\n');
    expect(csv[0].split(',').at(-1)).toBe('Side');
    const mine = csv.filter((r) => r.startsWith(`"${sid}"`));
    expect(mine.map((r) => r.split(',').at(-1))).toEqual(['1', '']);
    const json = (await (await fetch(`${baseUrl}/api/export/sessions.json?userId=${userId}`)).json()) as {
      sessions: Array<{ id: string; sets: Array<Record<string, unknown>> }>;
    };
    const sets = json.sessions.find((s) => s.id === sid)!.sets;
    expect(sets[0].side).toBe(1);
    expect(sets[1]).not.toHaveProperty('side');
  });

  it('MCP routine tools take perSide and explain sides; perSide is stored with the item', async () => {
    expect(WorkoutItemSchema.parse({ exerciseId: pallofId, sets: 2, targetReps: 10, targetWeightLb: 20, perSide: false }).perSide).toBe(false);
    expect(WorkoutItemSchema.parse({ exerciseId: pallofId, sets: 2, targetReps: 10, targetWeightLb: 20 })).not.toHaveProperty('perSide');
    expect(WorkoutItemSchema.parse({ exerciseId: pallofId, sets: 2, targetReps: 10, targetWeightLb: 20, perSide: 'yes' }).perSide).toBeUndefined();

    const client = new Client({ name: 'per-side-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    try {
      const tools = await client.listTools();
      for (const name of ['create_custom_workout', 'update_workout_template']) {
        const tool = tools.tools.find((x) => x.name === name)!;
        expect(tool.description).toMatch(/targetReps is per side/);
        expect(tool.description).toMatch(/perSide: false/);
        expect(tool.description).not.toMatch(/twice in a row/i);
        const item = JSON.stringify(tool.inputSchema);
        expect(item).toContain('perSide');
        expect(item).toMatch(/reps for EACH side/);
      }
      const res = await client.callTool({
        name: 'create_custom_workout',
        arguments: {
          userId,
          name: 'MCP per side',
          blocks: [
            {
              blockType: 'STRAIGHT_SET',
              restSeconds: 60,
              items: [
                { exerciseId: pallofId, sets: 2, targetReps: 10, targetWeightLb: 20 },
                { exerciseId: pallofId, sets: 1, targetReps: 8, targetWeightLb: 20, perSide: false },
              ],
            },
          ],
        },
      });
      const { templateId } = JSON.parse((res.content as Array<{ text: string }>)[0].text) as { templateId: string };
      templateIds.push(templateId);
      const stored = JSON.parse((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: templateId } })).blocksJson);
      expect(stored[0].items[0]).not.toHaveProperty('perSide');
      expect(stored[0].items[1].perSide).toBe(false);
      // What the kiosk and web run: 2 sets x 2 sides, then 1 one-side step.
      const steps = flattenPlanSteps(stored, serverOneSideLookup([{ id: pallofId, sides: 'one-side', unilateral: true }]));
      expect(steps.map((s) => s.side)).toEqual([1, 2, 1, 2, null]);
    } finally {
      await client.close();
    }
  });
});

// Types only: RoutineStep.side is 1 | 2 | null.
const _typeCheck: Pick<RoutineStep, 'side'> = { side: 2 };
void _typeCheck;
