import { randomUUID } from 'crypto';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { getUserProfileAndPrs, getUserStrengthHistory } from '../src/server/mcp/mcpServer';
import { listWorkoutTemplates } from '../src/server/services/routineList';
import { getWorkoutHistory } from '../src/server/services/workoutHistory';

// Workouts and sets deleted in a kiosk's History (synced deletion marks) stay stored so every device
// learns of the deletion, and every read that feeds agents or the web leaves them out: MCP
// get_workout_history, the records agents and the web show, routine "last done", and the exercise
// delete guard (which counts only live sets).
describe('Deleted history stays out of agent and web reads', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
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
    await prisma.personalRecord.create({
      data: { userId: u, exerciseId: press, maxWeightLb: 150, oneRepMaxEst: 175, updatedAt: new Date(t0) },
    });
    await prisma.personalRecord.create({
      data: { userId: u, exerciseId: fly, maxWeightLb: 60, oneRepMaxEst: 70, updatedAt: new Date(t0) },
    });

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
});
