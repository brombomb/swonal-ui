import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { computeOverloadSuggestion } from '../src/server/services/overloadSuggestion';
import { getUserProfileAndPrs, getUserStrengthHistory } from '../src/server/mcp/mcpServer';
import { PER_ARM_READ_NOTE } from '../src/server/mcp/resistanceModes';
import {
  flattenPlanSteps,
  getWorkoutHistory,
  MAX_PLAN_STEPS,
  matchSetsToPlan,
  parseSinceDate,
  targetsForSet,
  WorkoutHistoryArgsSchema,
} from '../src/server/services/workoutHistory';

type History = Awaited<ReturnType<typeof getWorkoutHistory>>;
type SessionOut = History['sessions'][number];

const DAY = 24 * 60 * 60 * 1000;
const T0 = Date.UTC(2026, 10, 1, 17, 0, 0); // 2026-11-01 17:00 UTC

const createdUsers: string[] = [];
let ids: Record<string, string> = {};

async function exerciseId(name: string): Promise<string> {
  const row = await prisma.exercise.findFirst({ where: { name, deletedAt: null } });
  if (!row) throw new Error(`seeded exercise missing: ${name}`);
  return row.id;
}

async function makeUser(name: string, weightUnit: 'LB' | 'KG' = 'LB') {
  const user = await prisma.user.create({ data: { name, weightUnit } });
  createdUsers.push(user.id);
  return user.id;
}

type SetSpec = [
  exercise: string,
  setNumber: number,
  weightLb: number,
  reps: number,
  opts?: { mode?: string; rpe?: number; assistedReps?: number },
];

/** A session whose sets are logged 2 minutes apart, starting 3 minutes after `start`. */
async function makeSession(
  userId: string,
  start: number,
  sets: SetSpec[],
  opts: { templateId?: string; finished?: boolean } = {}
) {
  const finishMs = start + (sets.length * 2 + 5) * 60_000;
  return prisma.workoutSession.create({
    data: {
      userId,
      templateId: opts.templateId ?? null,
      startedAt: new Date(start),
      completedAt: opts.finished === false ? null : new Date(finishMs),
      totalVolume: sets.reduce((a, [, , wt, reps]) => a + wt * reps, 0),
      setLogs: {
        create: sets.map(([ex, setNumber, weightLb, repsCompleted, o], i) => ({
          exerciseId: ids[ex],
          setNumber,
          weightLb,
          repsCompleted,
          volumeLb: weightLb * repsCompleted,
          mode: o?.mode ?? 'standard',
          rpe: o?.rpe ?? null,
          assistedReps: o?.assistedReps ?? null,
          timestamp: new Date(start + (3 + i * 2) * 60_000),
        })),
      },
    },
  });
}

function item(ex: string, sets: number, targetReps: number, targetWeightLb: number) {
  return { exerciseId: ids[ex], sets, targetReps, mode: 'standard', modifierPct: 0, targetWeightLb };
}

async function makeTemplate(userId: string, name: string, blocks: unknown[], updatedAt = new Date(T0 - DAY)) {
  return prisma.workoutTemplate.create({
    data: { userId, name, blocksJson: JSON.stringify(blocks), createdAt: updatedAt, updatedAt },
  });
}

const exerciseOf = (s: SessionOut, name: string) => {
  const ex = s.exercises.find((e) => e.name === name);
  if (!ex) throw new Error(`no ${name} in session`);
  return ex;
};

describe('MCP workout history (get_workout_history)', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;

  beforeAll(async () => {
    ids = {
      bench: await exerciseId('Bench Press'),
      row: await exerciseId('Seated Cable Row'),
      curl: await exerciseId('Bicep Curl'),
      rdl: await exerciseId('Romanian Deadlift'),
    };
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    for (const id of createdUsers) {
      await prisma.setLog.deleteMany({ where: { session: { userId: id } } }).catch(() => {});
      await prisma.user.delete({ where: { id } }).catch(() => {});
    }
    await srv.close();
    await prisma.$disconnect();
  });

  it('flattens routines like the kiosk: straight sets item by item, supersets and circuits by round', () => {
    const steps = flattenPlanSteps([
      { blockType: 'STRAIGHT_SET', restSeconds: 90, items: [{ exerciseId: 'a', sets: 2, targetReps: 5, targetWeightLb: 60 }] },
      {
        blockType: 'SUPERSET',
        restSeconds: 60,
        items: [
          { exerciseId: 'b', sets: 3, targetReps: 10, targetWeightLb: 50 },
          { exerciseId: 'c', sets: 2, targetReps: 12, targetWeightLb: 30, autoWeight: true },
        ],
      },
      { blockType: 'CIRCUIT', restSeconds: 45, items: [] },
    ]);
    expect(steps.map((s) => `${s.exerciseId}${s.setNumber}`)).toEqual(['a1', 'a2', 'b1', 'c1', 'b2', 'c2', 'b3']);
    expect(steps[3].targetWeightLb).toBeNull(); // AUTO weight: no fixed plan weight
    expect(steps[2]).toMatchObject({ blockIndex: 1, restSeconds: 60, targetReps: 10, targetWeightLb: 50 });
    expect(flattenPlanSteps('not blocks')).toEqual([]);
  });

  it('refuses to expand a routine past MAX_PLAN_STEPS sets and reports it as unreadable', async () => {
    const straight = (sets: number) => [{ blockType: 'STRAIGHT_SET', items: [{ exerciseId: 'a', sets: sets - 1 }, { exerciseId: 'b', sets: 1 }] }];
    const circuit = (sets: number) => [{ blockType: 'CIRCUIT', items: [{ exerciseId: 'a', sets }] }];
    expect(flattenPlanSteps(straight(MAX_PLAN_STEPS))).toHaveLength(MAX_PLAN_STEPS);
    expect(() => flattenPlanSteps(straight(MAX_PLAN_STEPS + 1))).toThrow(RangeError);
    expect(() => flattenPlanSteps(circuit(MAX_PLAN_STEPS + 1))).toThrow(RangeError);
    // Checked before anything is expanded: a billion sets returns at once.
    expect(() => flattenPlanSteps(circuit(1_000_000_000))).toThrow(RangeError);
    expect(() => flattenPlanSteps(straight(1_000_000_000))).toThrow(RangeError);

    // Many empty items next to one big one: the work stays proportional to the sets, not rounds x items.
    let reads = 0;
    const counting = (sets: number) => ({ exerciseId: 'z', get sets() { reads += 1; return sets; } });
    const wide = [{ blockType: 'CIRCUIT', items: [counting(MAX_PLAN_STEPS), ...Array.from({ length: 2000 }, () => counting(0))] }];
    expect(flattenPlanSteps(wide)).toHaveLength(MAX_PLAN_STEPS);
    expect(reads).toBeLessThan(10_000); // was ~2 million (1000 rounds x 2001 items)

    const u = await makeUser('History Huge Routine');
    const huge = await makeTemplate(u, 'Huge', [{ blockType: 'STRAIGHT_SET', items: [item('bench', 5000, 8, 50)] }]);
    await makeSession(u, T0, [['bench', 1, 50, 8]], { templateId: huge.id });
    const [s] = (await getWorkoutHistory({ userId: u })).sessions;
    expect(s.effort.planSource).toBe('routine-unreadable');
    expect(s.effort.setsPlanned).toBeNull();
    expect(exerciseOf(s, 'Bench Press').sets[0]).toEqual({ set: 1, weight: 50, reps: 8, mode: 'standard' });
  });

  it('takes sinceDate only as a real calendar date (UTC) or a date-time with Z or an offset', async () => {
    expect(parseSinceDate('2026-12-01')?.toISOString()).toBe('2026-12-01T00:00:00.000Z');
    expect(parseSinceDate('2028-02-29')?.toISOString()).toBe('2028-02-29T00:00:00.000Z');
    expect(parseSinceDate('2026-12-01T06:30:00Z')?.toISOString()).toBe('2026-12-01T06:30:00.000Z');
    expect(parseSinceDate('2026-12-01T06:30Z')?.toISOString()).toBe('2026-12-01T06:30:00.000Z');
    expect(parseSinceDate('2026-12-01T06:30:00.25-05:00')?.toISOString()).toBe('2026-12-01T11:30:00.250Z');
    expect(parseSinceDate('2026-12-01T00:00:00.123456+01:30')?.toISOString()).toBe('2026-11-30T22:30:00.123Z');
    for (const bad of [
      '2026-02-30', // Date.parse rolls this over to March 2
      '2026-13-01',
      '2027-02-29',
      '2026-12-01T00:00:00', // no offset: would be read in the server's own zone
      '2026-12-01T24:00:00Z',
      '2026-12-01T10:60:00Z',
      '2026-12-01T10:00:00+25:00',
      '2026-02-30T00:00:00Z',
      'Dec 1 2026',
      'yesterday-ish',
    ]) {
      expect(parseSinceDate(bad), bad).toBeNull();
      expect(WorkoutHistoryArgsSchema.safeParse({ userId: '00000000-0000-4000-8000-000000000000', sinceDate: bad }).success, bad).toBe(false);
    }
    const u = await makeUser('History Since Date');
    await expect(getWorkoutHistory({ userId: u, sinceDate: '2026-02-30' })).rejects.toThrow(/Invalid sinceDate/);
    // An empty or blank string is invalid too, not "no filter" (the schema refuses it as well).
    await makeSession(u, T0, [['bench', 1, 50, 8]]);
    for (const blank of ['', '   ']) {
      expect(WorkoutHistoryArgsSchema.safeParse({ userId: u, sinceDate: blank }).success).toBe(false);
      await expect(getWorkoutHistory({ userId: u, sinceDate: blank })).rejects.toThrow(/Invalid sinceDate/);
    }
    expect((await getWorkoutHistory({ userId: u, sinceDate: undefined })).sessions).toHaveLength(1);
  });

  it('pairs sets with steps in order when a move appears in two blocks, and prefers a set\'s own stepIndex', () => {
    const steps = flattenPlanSteps([
      { blockType: 'STRAIGHT_SET', items: [{ exerciseId: 'a', sets: 2, targetReps: 5 }] },
      { blockType: 'SUPERSET', items: [{ exerciseId: 'a', sets: 2, targetReps: 12 }, { exerciseId: 'b', sets: 2, targetReps: 12 }] },
    ]);
    const sets = [
      { id: 's1', exerciseId: 'a', setNumber: 1 },
      { id: 's2', exerciseId: 'a', setNumber: 2 },
      { id: 's3', exerciseId: 'a', setNumber: 1 },
      { id: 's4', exerciseId: 'b', setNumber: 1 },
      { id: 's5', exerciseId: 'a', setNumber: 2 },
      { id: 's6', exerciseId: 'a', setNumber: 3 }, // extra set: no step
    ];
    const m = matchSetsToPlan(sets, steps);
    expect(['s1', 's2', 's3', 's4', 's5'].map((id) => m.get(id)?.targetReps)).toEqual([5, 5, 12, 12, 12]);
    expect(m.get('s3')?.blockIndex).toBe(1);
    expect(m.has('s6')).toBe(false);

    // The plan-fields branch stores stepIndex on the set: it wins over the guess.
    const own = matchSetsToPlan([{ id: 'x', exerciseId: 'a', setNumber: 1, stepIndex: 2 }], steps);
    expect(own.get('x')?.stepIndex).toBe(2);
    // ... and targets stored on the set win over the routine's.
    expect(targetsForSet({ targetReps: 8, targetWeightLb: 40 }, steps[0])).toEqual({
      targetReps: 8,
      targetWeightLb: 40,
      fromSet: true,
    });
    expect(targetsForSet({}, steps[0])).toEqual({ targetReps: 5, targetWeightLb: null, fromSet: false });
  });

  it('marks new records per workout: first-ever, beat, tie, not beat, and a stored record older than the workout', async () => {
    const u = await makeUser('History PR');
    await makeSession(u, T0, [['bench', 1, 50, 10], ['bench', 2, 50, 10]]); // first time
    await makeSession(u, T0 + DAY, [['bench', 1, 55, 10]]); // beats both
    await makeSession(u, T0 + 2 * DAY, [['bench', 1, 55, 10]]); // ties
    await makeSession(u, T0 + 3 * DAY, [['bench', 1, 45, 10], ['bench', 2, 45, 0]]); // lower; 0 reps ignored
    await makeSession(u, T0 + 4 * DAY, [['bench', 1, 50, 15]]); // e1RM only (75 > 73.3)
    await makeSession(u, T0 + 5 * DAY, [['curl', 1, 20, 10]]); // stored record older than this: 30 lb
    await prisma.personalRecord.create({
      data: { userId: u, exerciseId: ids.curl, maxWeightLb: 30, oneRepMaxEst: 40, updatedAt: new Date(T0) },
    });

    const h = await getWorkoutHistory({ userId: u, limit: 10 });
    const [curlDay, e1rmDay, lower, tie, beat, first] = h.sessions;
    expect(exerciseOf(first, 'Bench Press').record).toEqual({
      newPr: false,
      firstTime: true,
      e1rm: { now: 66.7 },
      maxWeight: { now: 50 },
    });
    expect(exerciseOf(beat, 'Bench Press').record).toEqual({
      newPr: true,
      beat: ['e1rm', 'maxWeight'],
      e1rm: { before: 66.7, now: 73.3 },
      maxWeight: { before: 50, now: 55 },
    });
    expect(beat.newRecords).toEqual(['Bench Press: est. 1RM 66.7 lb → 73.3 lb']);
    expect(exerciseOf(tie, 'Bench Press').record).toMatchObject({ newPr: false });
    expect(tie.newRecords).toEqual([]);
    expect(exerciseOf(lower, 'Bench Press').record).toMatchObject({
      newPr: false,
      e1rm: { before: 73.3, now: 60 },
      maxWeight: { before: 55, now: 45 },
    });
    expect(lower.effort.zeroRepSets).toBe(1);
    expect(exerciseOf(e1rmDay, 'Bench Press').record).toMatchObject({ newPr: true, beat: ['e1rm'] });
    expect(exerciseOf(curlDay, 'Bicep Curl').record).toEqual({
      newPr: false,
      e1rm: { before: 40, now: 26.7 },
      maxWeight: { before: 30, now: 20 },
    });
  });

  it('gives the same next-weight hint as GET /api/overload, and the hint as of each older workout', async () => {
    const u = await makeUser('History Overload');
    await makeSession(u, T0, [['bench', 1, 50, 10], ['bench', 2, 50, 9], ['row', 1, 40, 6]]);
    await makeSession(u, T0 + DAY, [['bench', 1, 55, 8], ['bench', 2, 55, 7], ['row', 1, 40, 12], ['row', 2, 45, 9]]);
    await makeSession(u, T0 + 2 * DAY, [['curl', 1, 200, 12]]);

    const h = await getWorkoutHistory({ userId: u });
    const [curlDay, latest, older] = h.sessions;
    for (const [session, name, key] of [
      [latest, 'Bench Press', 'bench'],
      [latest, 'Seated Cable Row', 'row'],
      [curlDay, 'Bicep Curl', 'curl'],
    ] as const) {
      const rest = (await (await fetch(`${baseUrl}/api/overload/${u}/${ids[key]}`)).json()) as {
        ready: boolean;
        recommendedWeightLb: number;
        recommendedBumpLb: number;
      };
      const mine = exerciseOf(session, name).nextWeight;
      expect(mine.current).toBe(true);
      expect(mine.appRule.ready).toBe(rest.ready);
      expect(mine.appRule.weight).toBe(rest.recommendedWeightLb);
    }
    expect(exerciseOf(latest, 'Bench Press').nextWeight.appRule).toEqual({
      ready: false,
      weight: 55,
      change: 'none',
      basedOn: '55 lb x 7',
    });
    expect(exerciseOf(latest, 'Seated Cable Row').nextWeight.appRule).toMatchObject({ ready: true, weight: 50, change: '+5 lb' });
    expect(exerciseOf(curlDay, 'Bicep Curl').nextWeight.appRule).toMatchObject({ ready: false, weight: 200 }); // at the cap
    // Older workout: the hint right after it (50x9 after 50x10: two 8+ sets, same weight -> ready).
    expect(exerciseOf(older, 'Bench Press').nextWeight).toEqual({
      appRule: { ready: true, weight: 55, change: '+5 lb', basedOn: '50 lb x 9' },
      current: false,
    });

    // The shared rule with no sets still falls back to the stored record, as the REST route did.
    expect(computeOverloadSuggestion([], { maxWeightLb: 100 }).recommendedWeightLb).toBe(85);
    expect(computeOverloadSuggestion([], null).recommendedWeightLb).toBe(45);
  });

  it('compares straight sets with the routine: short sets, skipped sets and extra reps on the last set', async () => {
    const u = await makeUser('History Straight');
    const t = await makeTemplate(u, 'Push Pull', [
      { blockType: 'STRAIGHT_SET', restSeconds: 90, items: [item('bench', 3, 10, 50)] },
      { blockType: 'STRAIGHT_SET', restSeconds: 60, items: [item('row', 3, 10, 40)] },
    ]);
    await makeSession(
      u,
      T0,
      [
        ['bench', 1, 50, 10],
        ['bench', 2, 50, 10],
        ['bench', 3, 50, 13],
        ['row', 1, 40, 10],
        ['row', 2, 35, 8, { rpe: 9 }],
      ],
      { templateId: t.id }
    );
    const [s] = (await getWorkoutHistory({ userId: u })).sessions;
    expect(s.routine).toEqual({ id: t.id, name: 'Push Pull' });
    expect(s.effort).toMatchObject({
      planSource: 'routine',
      setsDone: 5,
      setsPlanned: 6,
      unplannedSets: 0,
      repsVsTarget: { compared: 5, hit: 4, short: 1, over: 1 },
      weightVsPlan: { compared: 5, lighter: 1, heavier: 0 },
      medianSecondsBetweenSetLogs: 120,
      plannedRestSeconds: 90,
      rpe: { sets: 1, average: 9 },
      lifterRating: null,
    });
    const bench = exerciseOf(s, 'Bench Press');
    expect(bench.sets[2]).toEqual({ set: 3, weight: 50, reps: 13, mode: 'standard', targetReps: 10, targetWeight: 50 });
    expect(bench.lastSetSignal).toEqual({ reps: 13, targetReps: 10, extraReps: 3, reading: 'likely too easy' });
    expect(bench.extraReps).toEqual({ sets: 1, total: 3 });
    const row = exerciseOf(s, 'Seated Cable Row');
    expect(row).toMatchObject({ setsDone: 2, setsPlanned: 3 });
    expect(row.lastSetSignal).toMatchObject({ extraReps: -2, reading: 'too hard (or the set was cut short)' });
    expect(s.effortSummary).toContain('Hit target reps on 4/5 sets');
    expect(s.effortSummary).toContain('1 set fell short by 2 reps in total (Seated Cable Row set 2: 8/10)');
    expect(s.effortSummary).toContain('Bench Press last set 13/10: 3 extra reps, likely too easy');
    expect(s.effortSummary).toContain('5/6 planned sets done');
    expect(s.effortSummary).toContain('1 set lighter than planned');
    expect(s.effortSummary).toContain('weight lowered mid-exercise: Seated Cable Row 40 lb → 35 lb');
    expect(s.effortSummary).toContain('RPE 9 average on 1 set');
    expect(s.durationMin).toBe(15);
    expect(s.durationBasis).toBe('start to finish');
    // The REST rule is unchanged by extra reps: it reads the last two sets only.
    expect(bench.nextWeight.appRule).toMatchObject({ ready: true, weight: 55 });
  });

  it('matches superset and circuit sets by round', async () => {
    const u = await makeUser('History Superset');
    const t = await makeTemplate(u, 'Arms Superset', [
      { blockType: 'SUPERSET', restSeconds: 60, items: [item('curl', 3, 10, 25), item('row', 2, 12, 30)] },
    ]);
    await makeSession(
      u,
      T0,
      [
        ['curl', 1, 25, 10],
        ['row', 1, 30, 12],
        ['curl', 2, 25, 10],
        ['row', 2, 30, 14],
        ['curl', 3, 25, 9],
        ['curl', 4, 25, 6], // an extra round not in the routine
      ],
      { templateId: t.id, finished: false }
    );
    const [s] = (await getWorkoutHistory({ userId: u })).sessions;
    expect(exerciseOf(s, 'Seated Cable Row').sets.map((x) => x.targetReps)).toEqual([12, 12]);
    expect(exerciseOf(s, 'Seated Cable Row').lastSetSignal).toMatchObject({ extraReps: 2, reading: 'likely too easy' });
    const curl = exerciseOf(s, 'Bicep Curl');
    expect(curl.sets.map((x) => x.targetReps ?? null)).toEqual([10, 10, 10, null]);
    expect(curl.sets[3].planned).toBe(false);
    expect(curl.lastSetSignal).toBeNull(); // the last curl set had no planned target
    expect(s.effort).toMatchObject({ setsPlanned: 5, unplannedSets: 1, repsVsTarget: { compared: 5, hit: 4, short: 1, over: 1 } });
    expect(s.finishedAt).toBeNull();
    expect(s.durationBasis).toBe('start to last set (not marked finished)');
    expect(s.durationMin).toBe(13);
  });

  it('says when the routine changed or was deleted after the workout, and handles a Free Lift or missing routine', async () => {
    const u = await makeUser('History Plan Status');
    const edited = await makeTemplate(u, 'Edited Later', [{ blockType: 'STRAIGHT_SET', items: [item('bench', 1, 8, 50)] }], new Date(T0 + 2 * DAY));
    const deleted = await makeTemplate(u, 'Deleted Routine', [{ blockType: 'STRAIGHT_SET', items: [item('bench', 1, 8, 50)] }]);
    const removed = await makeTemplate(u, 'Hard Deleted', [{ blockType: 'STRAIGHT_SET', items: [item('bench', 1, 8, 50)] }]);
    const broken = await makeTemplate(u, 'Broken JSON', []);
    await prisma.workoutTemplate.update({ where: { id: broken.id }, data: { blocksJson: '{not json', updatedAt: new Date(T0 - DAY) } });

    await makeSession(u, T0, [['bench', 1, 50, 8]], { templateId: edited.id });
    await makeSession(u, T0 + DAY, [['bench', 1, 50, 8]], { templateId: deleted.id });
    await makeSession(u, T0 + 2 * DAY, [['bench', 1, 50, 8]], { templateId: removed.id });
    await makeSession(u, T0 + 3 * DAY, [['bench', 1, 50, 8]]); // Free Lift
    await makeSession(u, T0 + 4 * DAY, [['bench', 1, 50, 8]], { templateId: broken.id });
    await prisma.workoutSession.create({ data: { userId: u, startedAt: new Date(T0 + 5 * DAY) } }); // no sets: skipped
    await prisma.workoutTemplate.update({ where: { id: deleted.id }, data: { deletedAt: new Date(T0 + 3 * DAY) } });
    await prisma.workoutTemplate.delete({ where: { id: removed.id } }); // the session keeps no link (SetNull)

    const h = await getWorkoutHistory({ userId: u, limit: 20 });
    expect(h.sessions).toHaveLength(5);
    const [brokenS, freeLift, removedS, deletedS, editedS] = h.sessions;
    expect(editedS.effort.planSource).toBe('routine-edited-later');
    expect(editedS.effortSummary).toContain('targets are uncertain');
    expect(exerciseOf(editedS, 'Bench Press').sets[0].targetReps).toBe(8);
    expect(deletedS.routine).toEqual({ id: deleted.id, name: 'Deleted Routine', deleted: true });
    expect(deletedS.effort.planSource).toBe('routine-deleted');
    expect(removedS.routine).toBeNull();
    expect(removedS.effort.planSource).toBe('none');
    expect(freeLift.effortSummary).toMatch(/^No routine targets \(Free Lift\)/);
    expect(exerciseOf(freeLift, 'Bench Press').lastSetSignal).toBeNull();
    expect(brokenS.routine).toEqual({ id: broken.id, name: 'Broken JSON' });
    expect(brokenS.effort.planSource).toBe('routine-unreadable');

    const since = await getWorkoutHistory({ userId: u, sinceDate: new Date(T0 + 3 * DAY).toISOString() });
    expect(since.sessions).toHaveLength(2);
    const limited = await getWorkoutHistory({ userId: u, limit: 1 });
    expect(limited.sessions.map((s) => s.id)).toEqual([brokenS.id]);
  });

  it('lists the reps Spotter or Burnout lightened apart from full-weight reps', async () => {
    const u = await makeUser('History Lighter Reps');
    await makeSession(u, T0, [
      ['bench', 1, 50, 8, { mode: 'chains+burnout', assistedReps: 12 }],
      ['bench', 2, 50, 0, { mode: 'chains+burnout', assistedReps: 5 }],
      ['bench', 3, 50, 10],
      // Only the lighter reps the 500-rep cap leaves after the full reps count (setVolume clampAssistedReps).
      ['bench', 4, 50, 495, { mode: 'burnout', assistedReps: 12 }],
      ['bench', 5, 50, 500, { mode: 'burnout', assistedReps: 3 }],
    ]);
    const [s] = (await getWorkoutHistory({ userId: u })).sessions;
    const sets = exerciseOf(s, 'Bench Press').sets;
    expect(sets.map((x) => [x.reps, x.assistedReps])).toEqual([
      [8, 12],
      [0, 5],
      [10, undefined],
      [495, 5],
      [500, undefined],
    ]);
    expect('assistedReps' in sets[2]).toBe(false);
    // A set of lighter reps only still has reps: it isn't a 0-rep set.
    expect(s.effort.zeroRepSets).toBe(0);
    expect(s.effortSummary).not.toContain('logged with 0 reps');
  });

  it('explains lighter reps in its notes', async () => {
    const u = await makeUser('History Lighter Reps Notes');
    await makeSession(u, T0, [['bench', 1, 50, 8]]);
    expect((await getWorkoutHistory({ userId: u })).notes.lighterReps).toContain('assistedReps');
  });

  it('SAFETY says every weight it returns is per arm, and marks Smart Bar moves', async () => {
    // Lifters now quote bar weights as the total the apps show (2x per arm). An agent must not pair such a total
    // with a per-arm number from here, or program it per arm (safety review F3).
    const u = await makeUser('History Bar Moves');
    await makeSession(u, T0, [['rdl', 1, 40, 8], ['bench', 1, 50, 8]]);

    const history = await getWorkoutHistory({ userId: u });
    expect(exerciseOf(history.sessions[0], 'Romanian Deadlift')).toMatchObject({ barMove: true });
    expect(exerciseOf(history.sessions[0], 'Romanian Deadlift').sets[0].weight).toBe(40); // per arm, as stored
    expect(exerciseOf(history.sessions[0], 'Bench Press')).not.toHaveProperty('barMove');
    expect(history.notes.weights).toBe(PER_ARM_READ_NOTE);

    const rdl = await getUserStrengthHistory({ userId: u, exerciseId: ids.rdl });
    expect(rdl.barMove).toBe(true);
    expect(rdl.recentLogs[0].weightLb).toBe(40);
    expect(await getUserStrengthHistory({ userId: u, exerciseId: ids.bench })).not.toHaveProperty('barMove');

    const prs = (await getUserProfileAndPrs(u)).personalRecords;
    expect(prs.find((p) => p.exerciseId === ids.rdl)).toMatchObject({ barMove: true, maxWeightLb: 40 });
    expect(prs.find((p) => p.exerciseId === ids.bench)).not.toHaveProperty('barMove');

    expect(PER_ARM_READ_NOTE).toMatch(/Every weight returned is per arm/);
    expect(PER_ARM_READ_NOTE).toMatch(/halve it/);
    const client = new Client({ name: 'history-per-arm-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    try {
      const { tools } = await client.listTools();
      const description = (name: string) => tools.find((t) => t.name === name)?.description ?? '';
      for (const name of ['get_user_strength_history', 'get_workout_history', 'list_workout_templates', 'queue_workout_for_session']) {
        expect(description(name), name).toContain(PER_ARM_READ_NOTE);
      }
      const { resourceTemplates } = await client.listResourceTemplates();
      for (const uri of ['swonal://users/{userId}/profile-and-prs', 'swonal://users/{userId}/workouts']) {
        expect(resourceTemplates.find((r) => r.uriTemplate === uri)?.description, uri).toContain(PER_ARM_READ_NOTE);
      }
    } finally {
      await client.close();
    }
  });

  it('shows weights in kg for a kg lifter (or when asked), and works over MCP', async () => {
    const u = await makeUser('History Kg', 'KG');
    const t = await makeTemplate(u, 'Kg Routine', [{ blockType: 'STRAIGHT_SET', restSeconds: 60, items: [item('bench', 2, 10, 50)] }]);
    await makeSession(u, T0, [['bench', 1, 50, 10], ['bench', 2, 50, 12]], { templateId: t.id });

    const kg = await getWorkoutHistory({ userId: u });
    expect(kg.unit).toBe('KG');
    const bench = exerciseOf(kg.sessions[0], 'Bench Press');
    expect(bench.sets[0]).toMatchObject({ weight: 22.5, targetWeight: 22.5 });
    expect(bench.nextWeight.appRule).toEqual({ ready: true, weight: 25, change: '+2.5 kg (5 lb)', basedOn: '22.5 kg x 12' });
    expect(bench.record).toEqual({ newPr: false, firstTime: true, e1rm: { now: 31.8 }, maxWeight: { now: 22.5 } });
    expect(kg.sessions[0].totalVolume).toBe(499); // 1100 lb

    const lb = await getWorkoutHistory({ userId: u, unit: 'LB' });
    expect(exerciseOf(lb.sessions[0], 'Bench Press').sets[0].weight).toBe(50);

    const client = new Client({ name: 'history-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    try {
      const tools = await client.listTools();
      expect(tools.tools.map((x) => x.name)).toContain('get_workout_history');
      const res = await client.callTool({ name: 'get_workout_history', arguments: { userId: u, limit: 3 } });
      const json = JSON.parse((res.content as Array<{ text: string }>)[0].text) as History;
      expect(json.unit).toBe('KG');
      expect(json.sessions[0].routine?.name).toBe('Kg Routine');
      expect(json.notes.effort).toContain('No lifter-reported effort rating exists');
      const bad = await client.callTool({ name: 'get_workout_history', arguments: { userId: u, sinceDate: 'yesterday-ish' } });
      expect(bad.isError).toBe(true);
    } finally {
      await client.close();
    }
  });
});
