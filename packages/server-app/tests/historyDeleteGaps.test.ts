import { randomUUID } from 'crypto';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { getUserProfileAndPrs, getUserStrengthHistory } from '../src/server/mcp/mcpServer';
import { aiCoachService } from '../src/server/services/aiCoach';
import { listWorkoutTemplates } from '../src/server/services/routineList';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';
import { getWorkoutHistory } from '../src/server/services/workoutHistory';
import { estimateOneRepMaxLb } from '../src/server/utils/units';

// Workouts and sets deleted in a kiosk's History (synced deletion marks) stay stored so every device
// learns of the deletion, and every read that feeds agents or the web leaves them out: MCP
// get_workout_history, the records agents and the web show, routine "last done", and the exercise
// delete guard (which counts only live sets).
describe('Deleted history stays out of agent and web reads', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  // The coach test saves its config: keep it in a file of its own, not the developer's settings.
  let settingsFile: string;
  const priorSettingsFile = process.env.SWONAL_SETTINGS_FILE;
  const stamp = Date.now();
  const DAY = 24 * 60 * 60 * 1000;
  const t0 = stamp - 10 * DAY;
  const userIds: string[] = [];
  const exerciseIds: string[] = [];

  type Row = Record<string, unknown>;
  const push = async (body: Row) => {
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId: 'tonal-delete-gaps-test', ...body }),
    });
    expect(res.status).toBe(200);
    return (await res.json()) as { acceptedCounts: Record<string, number> };
  };
  const makeUser = async (name: string) => {
    const u = await prisma.user.create({ data: { name: `${name} ${stamp}` } });
    userIds.push(u.id);
    return u.id;
  };
  /** Sets the stored record as a kiosk's would be (a push may already have stored one from live sets). */
  const storeRecord = (userId: string, exerciseId: string, maxWeightLb: number, oneRepMaxEst: number, updatedAt?: Date) => {
    const data = { maxWeightLb, oneRepMaxEst, ...(updatedAt ? { updatedAt } : {}) };
    return prisma.personalRecord.upsert({
      where: { userId_exerciseId: { userId, exerciseId } },
      create: { userId, exerciseId, ...data },
      update: data,
    });
  };
  const makeExercise = async (name: string) => {
    const id = randomUUID();
    await prisma.exercise.create({ data: { id, name: `${name} ${stamp}`, muscleGroup: 'Arms' } });
    exerciseIds.push(id);
    return id;
  };
  /** An edit-aware session row starting [day] days after t0; [deletedAt] marks it deleted. */
  const session = (id: string, userId: string, day: number, deletedAt?: number, extra: Row = {}): Row => ({
    id,
    userId,
    startedAt: new Date(t0 + day * DAY).toISOString(),
    completedAt: new Date(t0 + day * DAY + 30 * 60_000).toISOString(),
    totalVolume: 0,
    updatedAtMs: t0 + day * DAY,
    revisionMs: deletedAt ?? t0 + day * DAY,
    deletedAtMs: deletedAt ?? null,
    ...extra,
  });
  /** An edit-aware set [minute] minutes into the session that starts [day] days after t0. */
  const set = (
    id: string,
    sessionId: string,
    userId: string,
    exerciseId: string,
    day: number,
    minute: number,
    weightLb: number,
    reps: number,
    deletedAt?: number,
  ): Row => ({
    id,
    sessionId,
    exerciseId,
    userId,
    setNumber: minute,
    weightLb,
    repsCompleted: reps,
    volumeLb: weightLb * reps,
    timestamp: new Date(t0 + day * DAY + minute * 60_000).toISOString(),
    updatedAtMs: t0 + day * DAY + minute * 60_000,
    revisionMs: deletedAt ?? t0 + day * DAY + minute * 60_000,
    deletedAtMs: deletedAt ?? null,
  });

  beforeAll(async () => {
    settingsFile = path.join(os.tmpdir(), `swonal-history-delete-gaps-${stamp}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    aiCoachService.reloadFromSettings();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.workoutSession.deleteMany({ where: { userId: { in: userIds } } }).catch(() => {});
    await prisma.personalRecord.deleteMany({ where: { userId: { in: userIds } } }).catch(() => {});
    await prisma.workoutTemplate.deleteMany({ where: { userId: { in: userIds } } }).catch(() => {});
    await prisma.exercise.deleteMany({ where: { id: { in: exerciseIds } } }).catch(() => {});
    await prisma.user.deleteMany({ where: { id: { in: userIds } } }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
    if (priorSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = priorSettingsFile;
    invalidateRuntimeSettingsCache();
    aiCoachService.reloadFromSettings();
    fs.rmSync(settingsFile, { force: true });
  });

  it('get_workout_history leaves out deleted workouts, workouts with only deleted sets, and deleted sets', async () => {
    const u = await makeUser('Gaps History');
    const curl = await makeExercise('Gaps Curl');
    const del = t0 + 9 * DAY;
    const [early, dead, emptied, live] = ['early', 'dead', 'emptied', 'live'].map((k) => `gaps-${k}-${stamp}`);
    await push({
      sessions: [session(early, u, 0), session(dead, u, 1, del), session(emptied, u, 2), session(live, u, 3)],
      setLogs: [
        set(`${early}-1`, early, u, curl, 0, 3, 20, 10),
        // A deleted workout and a deleted set, both heavier than anything live.
        set(`${dead}-1`, dead, u, curl, 1, 3, 90, 10),
        set(`${emptied}-1`, emptied, u, curl, 2, 3, 80, 10, del),
        set(`${live}-1`, live, u, curl, 3, 3, 25, 10),
        set(`${live}-2`, live, u, curl, 3, 5, 70, 10, del),
      ],
    });

    const h = await getWorkoutHistory({ userId: u, limit: 10 });
    expect(h.sessions.map((s) => s.id)).toEqual([live, early]);
    const [latest] = h.sessions;
    const ex = latest.exercises[0];
    expect(ex.sets.map((s) => s.weight)).toEqual([25]);
    expect(ex.setsDone).toBe(1);
    // "Before" is the earlier live set only, so 25 lb is a new record.
    expect(ex.record).toMatchObject({ newPr: true, maxWeight: { before: 20, now: 25 } });
    expect(ex.nextWeight.appRule.basedOn).toBe('25 lb x 10');
    expect(ex.nextWeight.current).toBe(true);
  });

  it("get_workout_history doesn't count a stored record a deleted set raised; a record with no sets behind it still counts", async () => {
    const u = await makeUser('Gaps Stored');
    const press = await makeExercise('Gaps Press');
    const fly = await makeExercise('Gaps Fly');
    const [dead, live] = ['stored-dead', 'stored-live'].map((k) => `gaps-${k}-${stamp}`);
    await push({
      sessions: [session(dead, u, 0, t0 + 9 * DAY), session(live, u, 1)],
      setLogs: [
        set(`${dead}-1`, dead, u, press, 0, 3, 150, 5),
        set(`${live}-1`, live, u, press, 1, 3, 100, 5),
        set(`${live}-2`, live, u, fly, 1, 5, 40, 10),
      ],
    });
    // The deleted set's record, and a seeded one (no sets behind it), both older than the live workout.
    await storeRecord(u, press, 150, 175, new Date(t0));
    await storeRecord(u, fly, 60, 70, new Date(t0));

    const [s] = (await getWorkoutHistory({ userId: u })).sessions;
    expect(s.exercises.find((e) => e.exerciseId === press)?.record).toMatchObject({ newPr: false, firstTime: true });
    expect(s.exercises.find((e) => e.exerciseId === fly)?.record).toMatchObject({
      newPr: false,
      maxWeight: { before: 60, now: 40 },
    });
  });

  it('records for agents and the web (MCP profile and strength history, /api/prs, AI coach) follow live sets', async () => {
    const u = await makeUser('Gaps Records');
    const row = await makeExercise('Gaps Row');
    const gone = await makeExercise('Gaps Gone');
    const seeded = await makeExercise('Gaps Seeded');
    const sid = `gaps-records-${stamp}`;
    const del = t0 + 9 * DAY;
    await push({
      sessions: [session(sid, u, 1)],
      setLogs: [
        set(`${sid}-1`, sid, u, row, 1, 3, 100, 5),
        set(`${sid}-2`, sid, u, row, 1, 5, 150, 5, del),
        set(`${sid}-3`, sid, u, gone, 1, 7, 15, 2, del),
      ],
      // What the kiosk's stored (only-up) records say: raised by the deleted sets.
      personalRecords: [
        { id: randomUUID(), userId: u, exerciseId: row, oneRepMaxEst: 175, maxWeightLb: 150 },
        { id: randomUUID(), userId: u, exerciseId: gone, oneRepMaxEst: 16, maxWeightLb: 15 },
      ],
    });
    await prisma.personalRecord.create({
      data: { userId: u, exerciseId: seeded, maxWeightLb: 60, oneRepMaxEst: 70, updatedAt: new Date(t0) },
    });

    const profile = await getUserProfileAndPrs(u);
    expect(
      profile.personalRecords.map((p) => [p.exerciseId, p.maxWeightLb, p.oneRepMaxEstLb]).sort(),
    ).toEqual([
      [row, 100, 116.7],
      [seeded, 60, 70],
    ].sort());

    expect((await getUserStrengthHistory({ userId: u, exerciseId: row })).personalRecord).toMatchObject({
      maxWeightLb: 100,
      oneRepMaxEst: 116.7,
      displayMaxWeight: 100,
    });
    expect((await getUserStrengthHistory({ userId: u, exerciseId: gone })).personalRecord).toBeNull();

    const prs = (await (await fetch(`${baseUrl}/api/prs/${u}`)).json()) as Array<{
      exerciseId: string;
      maxWeightLb: number;
      oneRepMaxEst: number;
      exercise: { name: string };
    }>;
    expect(prs.map((p) => [p.exerciseId, p.maxWeightLb, p.oneRepMaxEst]).sort()).toEqual([
      [row, 100, 116.7],
      [seeded, 60, 70],
    ].sort());
    expect(prs.find((p) => p.exerciseId === row)?.exercise.name).toBe(`Gaps Row ${stamp}`);

    await fetch(`${baseUrl}/api/coach/config`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ provider: 'local', model: 'swonal-local-coach-v1' }),
    });
    // Saved to this file's own settings, not the developer's.
    expect(fs.existsSync(settingsFile)).toBe(true);
    // Only the seeded record and the live row remain; the row's record rose last (the set's day).
    const ask = (await (
      await fetch(`${baseUrl}/api/coach/ask`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: u, prompt: 'what is my best record?' }),
      })
    ).json()) as { reply: string };
    expect(ask.reply).toContain(`Gaps Row ${stamp} at 116.7 LB`);
  });

  it("a routine's last finished workout leaves out deleted workouts", async () => {
    const u = await makeUser('Gaps Routine');
    const tpl = await prisma.workoutTemplate.create({ data: { userId: u, name: `Gaps Routine ${stamp}`, blocksJson: '[]' } });
    const [kept, dead] = ['routine-kept', 'routine-dead'].map((k) => `gaps-${k}-${stamp}`);
    await push({
      sessions: [
        session(kept, u, 1, undefined, { templateId: tpl.id }),
        session(dead, u, 2, t0 + 9 * DAY, { templateId: tpl.id }),
      ],
    });
    const [listed] = await listWorkoutTemplates({ userId: u });
    expect(listed.lastCompletedAt?.toISOString()).toBe(new Date(t0 + DAY + 30 * 60_000).toISOString());
  });

  it('a synced deletion removes the stored record of an exercise left with no live set, and a pushed one for it is not stored again', async () => {
    const u = await makeUser('Gaps Stored Rows');
    const gone = await makeExercise('Gaps Rows Gone');
    const kept = await makeExercise('Gaps Rows Kept');
    const seeded = await makeExercise('Gaps Rows Seeded');
    const inWorkout = await makeExercise('Gaps Rows Workout');
    const [s1, s2] = ['rows-1', 'rows-2'].map((k) => `gaps-${k}-${stamp}`);
    const pr = (exerciseId: string, maxWeightLb: number, oneRepMaxEst: number) => ({
      id: randomUUID(),
      userId: u,
      exerciseId,
      maxWeightLb,
      oneRepMaxEst,
    });
    const stored = async (exerciseId: string) =>
      prisma.personalRecord.findUnique({ where: { userId_exerciseId: { userId: u, exerciseId } } });
    await push({
      sessions: [session(s1, u, 1), session(s2, u, 2)],
      setLogs: [
        set(`${s1}-1`, s1, u, gone, 1, 3, 15, 2),
        set(`${s1}-2`, s1, u, kept, 1, 5, 100, 5),
        set(`${s1}-3`, s1, u, kept, 1, 7, 150, 5),
        set(`${s2}-1`, s2, u, inWorkout, 2, 3, 50, 5),
      ],
      personalRecords: [pr(gone, 15, 16), pr(kept, 150, 175), pr(inWorkout, 50, 58.3)],
    });
    await prisma.personalRecord.create({ data: { userId: u, exerciseId: seeded, maxWeightLb: 60, oneRepMaxEst: 70 } });

    // A kiosk deletes the only set of one exercise and the heaviest of another, and still has the
    // first one's record dirty: the same push carries it.
    const del = t0 + 9 * DAY;
    await push({
      setLogs: [set(`${s1}-1`, s1, u, gone, 1, 3, 15, 2, del), set(`${s1}-3`, s1, u, kept, 1, 7, 150, 5, del)],
      personalRecords: [pr(gone, 15, 16)],
    });
    expect(await stored(gone)).toBeNull();
    // Sync keeps the higher of two records, so one with live sets left isn't lowered (readers use live sets).
    expect(await stored(kept)).toMatchObject({ maxWeightLb: 150, oneRepMaxEst: 175 });
    expect(await stored(seeded)).toMatchObject({ maxWeightLb: 60 });

    // Another device that still holds the old record can't bring it back.
    await push({ personalRecords: [pr(gone, 15, 16)] });
    expect(await stored(gone)).toBeNull();

    // A deleted workout: its exercises' records go too; its undo (with the kiosk's record) restores it.
    await push({ sessions: [session(s2, u, 2, del)] });
    expect(await stored(inWorkout)).toBeNull();
    await push({
      sessions: [session(s2, u, 2, undefined, { revisionMs: del + 1 })],
      personalRecords: [pr(inWorkout, 50, 58.3)],
    });
    expect(await stored(inWorkout)).toMatchObject({ maxWeightLb: 50 });

    // A workout brought back without its record (the kiosk that had it in progress refused the
    // deletion and pushes it back live): the record is rebuilt from its live sets.
    await push({ sessions: [session(s2, u, 2, del + 2, { revisionMs: del + 2 })] });
    expect(await stored(inWorkout)).toBeNull();
    await push({ sessions: [session(s2, u, 2, undefined, { revisionMs: del + 3 })] });
    expect(await stored(inWorkout)).toMatchObject({ maxWeightLb: 50, oneRepMaxEst: 58.3 });
  });

  it('a set logged over REST is a new PR against the live record, not one a deleted set raised', async () => {
    const u = await makeUser('Gaps REST PR');
    const ex = await makeExercise('Gaps REST Press');
    const sid = `gaps-rest-pr-${stamp}`;
    await push({
      sessions: [session(sid, u, 1)],
      setLogs: [set(`${sid}-1`, sid, u, ex, 1, 3, 100, 5), set(`${sid}-2`, sid, u, ex, 1, 5, 150, 5, t0 + 9 * DAY)],
      personalRecords: [{ id: randomUUID(), userId: u, exerciseId: ex, maxWeightLb: 150, oneRepMaxEst: 175 }],
    });
    const created = (await (
      await fetch(`${baseUrl}/api/sessions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: u }),
      })
    ).json()) as { id: string };
    const logSet = async (weightLb: number) =>
      (await (
        await fetch(`${baseUrl}/api/sessions/${created.id}/sets`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: u, exerciseId: ex, setNumber: 1, weightLb, repsCompleted: 5, restSeconds: 0 }),
        })
      ).json()) as { newPr: boolean };
    expect((await logSet(120)).newPr).toBe(true);
    expect((await logSet(110)).newPr).toBe(false);
    // The stored (synced, only-up) record keeps 150.
    expect(
      (await prisma.personalRecord.findUniqueOrThrow({ where: { userId_exerciseId: { userId: u, exerciseId: ex } } })).maxWeightLb,
    ).toBe(150);
  });

  it("get_workout_history doesn't count a stored record an edited set raised", async () => {
    const u = await makeUser('Gaps Edited');
    const ex = await makeExercise('Gaps Edited Row');
    const [first, later] = ['edited-first', 'edited-later'].map((k) => `gaps-${k}-${stamp}`);
    await push({ sessions: [session(first, u, 0), session(later, u, 1)], setLogs: [set(`${first}-1`, first, u, ex, 0, 3, 180, 5)] });
    await storeRecord(u, ex, 180, 210, new Date(t0));
    // A typo fixed in History: 180 lb was really 50 lb.
    await push({ setLogs: [{ ...set(`${first}-1`, first, u, ex, 0, 3, 50, 5), revisionMs: t0 + 9 * DAY }] });
    await push({ setLogs: [set(`${later}-1`, later, u, ex, 1, 3, 60, 5)] });

    const [latest] = (await getWorkoutHistory({ userId: u })).sessions;
    expect(latest.exercises[0].record).toMatchObject({ newPr: true, maxWeight: { before: 50, now: 60 } });
  });

  it('deleting an exercise counts only live sets: deleted sets and deleted workouts no longer block it', async () => {
    const u = await makeUser('Gaps Exercise');
    const setGone = await makeExercise('Gaps Delete Set');
    const workoutGone = await makeExercise('Gaps Delete Workout');
    const stillUsed = await makeExercise('Gaps Still Used');
    const [kept, dead] = ['exercise-kept', 'exercise-dead'].map((k) => `gaps-${k}-${stamp}`);
    const del = t0 + 9 * DAY;
    await push({
      sessions: [session(kept, u, 1), session(dead, u, 2, del)],
      setLogs: [
        set(`${kept}-1`, kept, u, setGone, 1, 3, 20, 10, del),
        set(`${dead}-1`, dead, u, workoutGone, 2, 3, 20, 10),
        set(`${kept}-2`, kept, u, stillUsed, 1, 5, 20, 10),
        set(`${dead}-2`, dead, u, stillUsed, 2, 5, 20, 10),
      ],
    });
    const remove = (id: string) => fetch(`${baseUrl}/api/exercises/${id}`, { method: 'DELETE' });

    for (const id of [setGone, workoutGone]) {
      const res = await remove(id);
      expect(res.status).toBe(200);
      expect((await prisma.exercise.findUniqueOrThrow({ where: { id } })).deletedAt).not.toBeNull();
    }
    // The deleted sets stay stored (sync still tells every device), pointing at the soft-deleted exercise.
    expect(await prisma.setLog.count({ where: { exerciseId: { in: [setGone, workoutGone] } } })).toBe(2);

    const refused = await remove(stillUsed);
    expect(refused.status).toBe(409);
    expect(((await refused.json()) as { error: string }).error).toBe('Cannot delete exercise with 1 logged sets.');
  });
  it("get_workout_history skips a workout where only a partner's sets are left live", async () => {
    const a = await makeUser('Gaps Owner');
    const b = await makeUser('Gaps Partner');
    const ex = await makeExercise('Gaps Shared Squat');
    const [older, shared] = ['partner-older', 'partner-shared'].map((k) => `gaps-${k}-${stamp}`);
    await push({
      sessions: [session(older, a, 0), session(shared, a, 1)],
      setLogs: [
        set(`${older}-1`, older, a, ex, 0, 3, 40, 5),
        // The owner deleted their only set of the shared workout; the partner's stays.
        set(`${shared}-1`, shared, a, ex, 1, 3, 50, 5, t0 + 9 * DAY),
        set(`${shared}-2`, shared, b, ex, 1, 5, 60, 5),
      ],
    });
    // Limit 1: the shared workout mustn't take the only slot (or fail the request).
    const h = await getWorkoutHistory({ userId: a, limit: 1 });
    expect(h.sessions.map((s) => s.id)).toEqual([older]);
  });

  it("get_workout_history doesn't count a stored record a set edited to 0 reps raised", async () => {
    const u = await makeUser('Gaps Zeroed');
    const ex = await makeExercise('Gaps Zeroed Row');
    const [first, later] = ['zeroed-first', 'zeroed-later'].map((k) => `gaps-${k}-${stamp}`);
    await push({
      sessions: [session(first, u, 0), session(later, u, 1)],
      setLogs: [set(`${first}-1`, first, u, ex, 0, 3, 180, 5), set(`${first}-2`, first, u, ex, 0, 5, 50, 5)],
    });
    await storeRecord(u, ex, 180, 210, new Date(t0));
    // The 180 lb set's reps fixed to 0 in History (the set never happened).
    await push({ setLogs: [{ ...set(`${first}-1`, first, u, ex, 0, 3, 180, 0), revisionMs: t0 + 9 * DAY }] });
    await push({ setLogs: [set(`${later}-1`, later, u, ex, 1, 3, 60, 5)] });

    const [latest] = (await getWorkoutHistory({ userId: u })).sessions;
    expect(latest.exercises[0].record).toMatchObject({ newPr: true, maxWeight: { before: 50, now: 60 } });
  });

  it('a set stored without its lifter neither removes nor creates a stored record', async () => {
    const a = await makeUser('Gaps Inferred Owner');
    const b = await makeUser('Gaps Inferred Partner');
    const seeded = await makeExercise('Gaps Inferred Seeded');
    const made = await makeExercise('Gaps Inferred Made');
    const [s1, s2] = ['inferred-1', 'inferred-2'].map((k) => `gaps-${k}-${stamp}`);
    const stored = (userId: string, exerciseId: string) =>
      prisma.personalRecord.findUnique({ where: { userId_exerciseId: { userId, exerciseId } } });
    // The owner's seeded record (e.g. an import), and a set with no lifter in their workout: the
    // server takes it for the owner's, but it may be a partner's whose lifter a later push names.
    await prisma.personalRecord.create({ data: { userId: a, exerciseId: seeded, maxWeightLb: 60, oneRepMaxEst: 70 } });
    await push({
      sessions: [session(s1, a, 1), session(s2, a, 2)],
      setLogs: [
        { ...set(`${s1}-1`, s1, a, seeded, 1, 3, 40, 5), userId: null },
        { ...set(`${s2}-1`, s2, a, made, 2, 3, 100, 5), userId: null },
      ],
    });
    // No record is made for the owner from a set that may not be theirs.
    expect(await stored(a, made)).toBeNull();

    // Deleting the lifterless set leaves the seeded record: no set of the owner's own was deleted.
    await push({ setLogs: [{ ...set(`${s1}-1`, s1, a, seeded, 1, 3, 40, 5, t0 + 9 * DAY), userId: null }] });
    expect(await stored(a, seeded)).toMatchObject({ maxWeightLb: 60, oneRepMaxEst: 70 });

    // A later push names the partner: the owner keeps the seeded record and gets none for the other.
    await push({ setLogs: [{ ...set(`${s1}-1`, s1, b, seeded, 1, 3, 40, 5, t0 + 9 * DAY) }, set(`${s2}-1`, s2, b, made, 2, 3, 100, 5)] });
    expect(await stored(a, seeded)).toMatchObject({ maxWeightLb: 60, oneRepMaxEst: 70 });
    expect(await stored(a, made)).toBeNull();
    const prs = (await (await fetch(`${baseUrl}/api/prs/${a}`)).json()) as Array<{ exerciseId: string; maxWeightLb: number }>;
    expect(prs.map((p) => [p.exerciseId, p.maxWeightLb])).toEqual([[seeded, 60]]);
  });

  it('the estimated 1RM rounds an exact tie to even, as the kiosk does; other values are unchanged', () => {
    // 7.5 x 3 = 8.25 and 7.25 x 1 = 7.25, exact ties at 0.1 lb: the kiosk stores 8.2 and 7.2.
    expect(estimateOneRepMaxLb(7.5, 3)).toBe(8.2);
    expect(estimateOneRepMaxLb(7.25, 1)).toBe(7.2);
    expect(estimateOneRepMaxLb(7.75, 1)).toBe(7.8);
    expect(estimateOneRepMaxLb(100, 10)).toBe(133.3);
    expect(estimateOneRepMaxLb(100, 5)).toBe(116.7);
    expect(estimateOneRepMaxLb(150, 5)).toBe(175);
  });
});
