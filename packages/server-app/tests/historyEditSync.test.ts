import { randomUUID } from 'crypto';
import { createServer, Server } from 'http';
import { AddressInfo } from 'net';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { getUserStrengthHistory, getUserWorkouts } from '../src/server/mcp/mcpServer';
import { MAX_HISTORY_MS } from '../src/server/routes/syncRoutes';
import { isNewerRevision, workingMaxWeightLb } from '../src/server/services/historyEdits';
import { homeAssistantBus } from '../src/server/integrations/homeAssistantBus';
import { sessionCoordinator } from '../src/server/services/sessionState';

// PR 14b: sync carries history edits and deletion marks (update-if-newer on each row's revision),
// recomputes workout volume from live sets, and server reads leave deleted rows out.
describe('History edits and deletion marks over sync', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const stamp = Date.now();
  const exerciseId = randomUUID();
  // Only the read test's sets use this one, so its reads see nothing from the other tests.
  const readsExerciseId = randomUUID();
  const userId = DEFAULT_USERS.USER_ONE_ID;
  const t0 = stamp - 60 * 60 * 1000;
  const sessionIds: string[] = [];

  type Row = Record<string, unknown>;
  const session = (id: string, extra: Row = {}): Row => ({
    id,
    userId,
    startedAt: new Date(t0).toISOString(),
    completedAt: new Date(t0 + 30 * 60 * 1000).toISOString(),
    totalVolume: 0,
    updatedAtMs: t0,
    ...extra,
  });
  const set = (id: string, sessionId: string, extra: Row = {}): Row => ({
    id,
    sessionId,
    exerciseId,
    setNumber: 1,
    weightLb: 100,
    repsCompleted: 5,
    volumeLb: 500,
    timestamp: new Date(t0 + 60_000).toISOString(),
    updatedAtMs: t0 + 60_000,
    userId,
    ...extra,
  });
  const push = async (body: Row) => {
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId: 'tonal-edit-test', ...body }),
    });
    expect(res.status).toBe(200);
    return (await res.json()) as { acceptedCounts: Record<string, number>; historyEditSync?: boolean };
  };
  const newSession = (suffix: string) => {
    const id = `edit-sync-sess-${suffix}-${stamp}`;
    sessionIds.push(id);
    return id;
  };

  // A stand-in daemon on loopback: counts WEIGHT OFF requests (POST /api/motor/disable).
  let daemon: Server;
  let motorDisables = 0;
  let daemonRefuses = false;

  beforeAll(async () => {
    daemon = createServer((req, res) => {
      if (req.method === 'POST' && req.url === '/api/motor/disable') motorDisables += 1;
      if (daemonRefuses) res.statusCode = 500;
      res.end('{}');
    });
    await new Promise<void>((resolve) => daemon.listen(0, '127.0.0.1', resolve));
    const daemonHttpUrl = `http://127.0.0.1:${(daemon.address() as AddressInfo).port}`;
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false, daemonHttpUrl });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    await prisma.exercise.create({ data: { id: exerciseId, name: `Edit Sync Row ${stamp}`, muscleGroup: 'Back' } });
    await prisma.exercise.create({ data: { id: readsExerciseId, name: `Edit Sync Curl ${stamp}`, muscleGroup: 'Arms' } });
  });

  afterAll(async () => {
    await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds } } }).catch(() => {});
    await prisma.exercise.deleteMany({ where: { id: { in: [exerciseId, readsExerciseId] } } }).catch(() => {});
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  it('stores a pushed edit only when its revision is newer, and recomputes the workout volume', async () => {
    const sid = newSession('edit');
    const a = `edit-sync-a-${stamp}`;
    const b = `edit-sync-b-${stamp}`;
    const res = await push({
      sessions: [session(sid, { totalVolume: 1000, revisionMs: t0, deletedAtMs: null })],
      setLogs: [set(a, sid, { revisionMs: t0 + 60_000, deletedAtMs: null }), set(b, sid, { revisionMs: t0 + 60_000 })],
    });
    expect(res.historyEditSync).toBe(true);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({
      revisionMs: t0 + 60_000,
      deletedAtMs: null,
    });

    // Newer edit: weight/reps/volume change, the workout total follows.
    await push({ setLogs: [set(a, sid, { weightLb: 120, repsCompleted: 6, volumeLb: 720, revisionMs: t0 + 120_000 })] });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({
      weightLb: 120,
      repsCompleted: 6,
      volumeLb: 720,
      revisionMs: t0 + 120_000,
    });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).totalVolume).toBe(1220);

    // Older or equal revisions change nothing.
    await push({ setLogs: [set(a, sid, { weightLb: 90, volumeLb: 450, revisionMs: t0 + 90_000 })] });
    await push({ setLogs: [set(a, sid, { weightLb: 95, volumeLb: 475, revisionMs: t0 + 120_000 })] });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).weightLb).toBe(120);

    // A push with the edit under another workout doesn't touch the set.
    await push({ setLogs: [set(a, `other-${sid}`, { weightLb: 10, volumeLb: 50, revisionMs: t0 + 999_000 })] });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).weightLb).toBe(120);
  });

  it("an older kiosk's push (no revisionMs) never reverts an edit, clears a mark, or restores a deleted set's volume", async () => {
    const sid = newSession('old-peer');
    const a = `edit-sync-old-a-${stamp}`;
    const b = `edit-sync-old-b-${stamp}`;
    await push({
      sessions: [session(sid, { revisionMs: t0 })],
      setLogs: [set(a, sid, { revisionMs: t0 + 60_000 }), set(b, sid, { revisionMs: t0 + 60_000 })],
    });
    await push({
      setLogs: [
        set(a, sid, { weightLb: 110, volumeLb: 550, revisionMs: t0 + 120_000 }),
        set(b, sid, { deletedAtMs: t0 + 130_000, revisionMs: t0 + 130_000 }),
      ],
    });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).totalVolume).toBe(550);

    // The older kiosk still has the original values, a later stamp, and the old (higher) total.
    const legacy = await push({
      sessions: [session(sid, { totalVolume: 1000, updatedAtMs: stamp })],
      setLogs: [set(a, sid, { updatedAtMs: stamp }), set(b, sid, { updatedAtMs: stamp })],
    });
    expect(legacy.acceptedCounts.setLogs).toBe(0);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({ weightLb: 110, deletedAtMs: null });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: b } })).deletedAtMs).toBe(t0 + 130_000);
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).totalVolume).toBe(550);
  });

  it('a set stored before PR 14b (no revision) takes a later edit', async () => {
    const sid = newSession('legacy');
    const a = `edit-sync-legacy-${stamp}`;
    await push({ sessions: [session(sid)], setLogs: [set(a, sid)] });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).revisionMs).toBeNull();
    await push({ setLogs: [set(a, sid, { repsCompleted: 8, volumeLb: 800, revisionMs: t0 + 61_000 })] });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).repsCompleted).toBe(8);
  });

  it("a stored revision past the ceiling (a pre-14b row's own time) compares saturated, so a repair at the ceiling wins", () => {
    // Prisma can't write such a date, but a stored row's fallback revision is compared saturated anyway.
    const past = MAX_HISTORY_MS + 1_000_000_000;
    expect(isNewerRevision(MAX_HISTORY_MS, past)).toBe(true);
    expect(isNewerRevision(MAX_HISTORY_MS - 1, past)).toBe(false);
    expect(isNewerRevision(MAX_HISTORY_MS, MAX_HISTORY_MS)).toBe(true);
    // Below the ceiling an equal revision still changes nothing.
    expect(isNewerRevision(t0, t0)).toBe(false);
    expect(isNewerRevision(t0 + 1, t0)).toBe(true);
    expect(isNewerRevision(null, t0)).toBe(false);
  });

  it('carries a workout deletion and its undo, and delta pulls return the marks', async () => {
    const sid = newSession('delete');
    const a = `edit-sync-del-a-${stamp}`;
    await push({ sessions: [session(sid, { revisionMs: t0 })], setLogs: [set(a, sid, { revisionMs: t0 + 60_000 })] });

    const since = Date.now();
    const del = t0 + 200_000;
    await push({
      sessions: [session(sid, { revisionMs: del, deletedAtMs: del })],
      setLogs: [set(a, sid, { revisionMs: del, deletedAtMs: del })],
    });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).deletedAtMs).toBe(del);

    const pull = await fetch(`${baseUrl}/api/sync/pull?since=${since}`);
    const body = (await pull.json()) as {
      sessions: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
      setLogs: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
    };
    expect(body.sessions.find((s) => s.id === sid)).toMatchObject({ deletedAtMs: del, revisionMs: del });
    expect(body.setLogs.find((l) => l.id === a)).toMatchObject({ deletedAtMs: del, revisionMs: del });

    // An older mark loses; a newer undo (deletedAtMs null) brings the workout back.
    await push({ sessions: [session(sid, { revisionMs: del - 1, deletedAtMs: null })] });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).deletedAtMs).toBe(del);
    await push({
      sessions: [session(sid, { revisionMs: del + 1, deletedAtMs: null })],
      setLogs: [set(a, sid, { revisionMs: del + 1, deletedAtMs: null })],
    });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).deletedAtMs).toBeNull();
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).deletedAtMs).toBeNull();
  });

  it('a newer edit-aware row that omits deletedAtMs keeps the stored mark; only an explicit null undoes it', async () => {
    const sid = newSession('omit-mark');
    const a = `edit-sync-omit-a-${stamp}`;
    const del = t0 + 300_000;
    await push({
      sessions: [session(sid, { revisionMs: del, deletedAtMs: del })],
      setLogs: [set(a, sid, { revisionMs: del, deletedAtMs: del })],
    });

    // Newer revision, no deletedAtMs: the edit applies, the deletion mark stays.
    await push({
      sessions: [session(sid, { revisionMs: del + 1 })],
      setLogs: [set(a, sid, { weightLb: 110, volumeLb: 550, revisionMs: del + 1 })],
    });
    expect(await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).toMatchObject({
      deletedAtMs: del,
      revisionMs: del + 1,
    });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({
      weightLb: 110,
      deletedAtMs: del,
      revisionMs: del + 1,
    });

    // An explicit null still undoes.
    await push({
      sessions: [session(sid, { revisionMs: del + 2, deletedAtMs: null })],
      setLogs: [set(a, sid, { revisionMs: del + 2, deletedAtMs: null })],
    });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).deletedAtMs).toBeNull();
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).deletedAtMs).toBeNull();
  });

  it('the newest change wins: a set edited after another kiosk deleted its workout brings the workout back', async () => {
    const sid = newSession('edit-vs-delete');
    const a = `edit-sync-evd-a-${stamp}`;
    const b = `edit-sync-evd-b-${stamp}`;
    await push({
      sessions: [session(sid, { revisionMs: t0 })],
      setLogs: [set(a, sid, { revisionMs: t0 + 60_000 }), set(b, sid, { revisionMs: t0 + 60_000 })],
    });
    // Kiosk B deletes the workout (its mark, and each live set's).
    const del = t0 + 200_000;
    await push({
      sessions: [session(sid, { deletedAtMs: del, revisionMs: del })],
      setLogs: [set(a, sid, { deletedAtMs: del, revisionMs: del }), set(b, sid, { deletedAtMs: del, revisionMs: del })],
    });
    // Kiosk A, not yet pulled, edits set a later: the edit also updates its workout.
    const edit = t0 + 300_000;
    await push({
      sessions: [session(sid, { deletedAtMs: null, revisionMs: edit })],
      setLogs: [set(a, sid, { repsCompleted: 6, volumeLb: 600, deletedAtMs: null, revisionMs: edit })],
    });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).deletedAtMs).toBeNull();
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({ repsCompleted: 6, deletedAtMs: null });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: b } })).deletedAtMs).toBe(del);
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).totalVolume).toBe(600);
  });

  it('pull gives a row stored before PR 14b its set or start time as the revision', async () => {
    const sid = newSession('pull-legacy');
    const a = `edit-sync-pull-legacy-${stamp}`;
    await push({ sessions: [session(sid)], setLogs: [set(a, sid)] });
    const body = (await (await fetch(`${baseUrl}/api/sync/pull?since=0`)).json()) as {
      sessions: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
      setLogs: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
    };
    expect(body.sessions.find((s) => s.id === sid)).toMatchObject({ deletedAtMs: null, revisionMs: t0 });
    expect(body.setLogs.find((l) => l.id === a)).toMatchObject({ deletedAtMs: null, revisionMs: t0 + 60_000 });
  });

  it('leaves deleted sets and workouts out of REST, exports, MCP and the overload hint', async () => {
    const liveSid = newSession('reads-live');
    const deadSid = newSession('reads-dead');
    const liveSet = `edit-sync-reads-live-${stamp}`;
    const deadSet = `edit-sync-reads-dead-${stamp}`;
    const setInDeadWorkout = `edit-sync-reads-in-dead-${stamp}`;
    const del = t0 + 300_000;
    // The deleted set and the deleted workout's set are the most recent (and heaviest) ones.
    await push({
      sessions: [session(liveSid, { revisionMs: t0 }), session(deadSid, { revisionMs: del, deletedAtMs: del })],
      setLogs: [
        set(liveSet, liveSid, { exerciseId: readsExerciseId, revisionMs: t0 + 60_000 }),
        set(deadSet, liveSid, {
          exerciseId: readsExerciseId,
          weightLb: 180,
          volumeLb: 900,
          timestamp: new Date(t0 + 120_000).toISOString(),
          revisionMs: del,
          deletedAtMs: del,
        }),
        set(setInDeadWorkout, deadSid, {
          exerciseId: readsExerciseId,
          weightLb: 190,
          volumeLb: 950,
          timestamp: new Date(t0 + 180_000).toISOString(),
          revisionMs: t0 + 180_000,
        }),
      ],
    });

    const sessions = (await (await fetch(`${baseUrl}/api/sessions?userId=${userId}`)).json()) as Array<{
      id: string;
      totalVolume: number;
      setLogs: Array<{ id: string }>;
    }>;
    expect(sessions.map((s) => s.id)).not.toContain(deadSid);
    const live = sessions.find((s) => s.id === liveSid);
    expect(live?.setLogs.map((l) => l.id)).toEqual([liveSet]);
    expect(live?.totalVolume).toBe(500);

    const csv = await (await fetch(`${baseUrl}/api/export/sessions.csv?userId=${userId}`)).text();
    expect(csv).toContain(liveSid);
    expect(csv).not.toContain(deadSid);
    expect(csv.split('\n').filter((line) => line.includes(liveSid))).toHaveLength(1);
    const json = (await (await fetch(`${baseUrl}/api/export/sessions.json?userId=${userId}`)).json()) as {
      sessions: Array<{ id: string; sets: unknown[] }>;
    };
    expect(json.sessions.map((s) => s.id)).not.toContain(deadSid);
    expect(json.sessions.find((s) => s.id === liveSid)?.sets).toHaveLength(1);

    const workouts = await getUserWorkouts(userId);
    expect(workouts.sessions.map((s) => s.id)).not.toContain(deadSid);
    expect(workouts.sessions.find((s) => s.id === liveSid)?.setLogs.map((l) => l.id)).toEqual([liveSet]);
    const strength = await getUserStrengthHistory({ userId, exerciseId: readsExerciseId });
    expect(strength.recentLogs.map((l) => l.weightLb)).toEqual([100]);

    const overload = (await (await fetch(`${baseUrl}/api/overload/${userId}/${readsExerciseId}`)).json()) as {
      lastWeightLb: number | null;
    };
    expect(overload.lastWeightLb).toBe(100);

    // A deleted workout can't take new sets or be completed through REST.
    const addSet = await fetch(`${baseUrl}/api/sessions/${deadSid}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ exerciseId: readsExerciseId, setNumber: 2, weightLb: 50, repsCompleted: 5 }),
    });
    expect(addSet.status).toBe(404);
    const complete = await fetch(`${baseUrl}/api/sessions/${deadSid}/complete`, { method: 'POST' });
    expect(complete.status).toBe(404);
  });

  it("a deleted or lowered set stops raising the working weight that partner rotation and the overload hint start from", async () => {
    const prExerciseId = randomUUID();
    const seededExerciseId = randomUUID();
    await prisma.exercise.create({ data: { id: prExerciseId, name: `Edit Sync Press ${stamp}`, muscleGroup: 'Chest' } });
    await prisma.exercise.create({ data: { id: seededExerciseId, name: `Edit Sync Fly ${stamp}`, muscleGroup: 'Chest' } });
    try {
      const sid = newSession('pr');
      const heavy = `edit-sync-pr-heavy-${stamp}`;
      const light = `edit-sync-pr-light-${stamp}`;
      // The stored record keeps 180 lb: sync only ever raises it.
      await push({
        sessions: [session(sid, { revisionMs: t0 })],
        setLogs: [
          set(heavy, sid, { exerciseId: prExerciseId, weightLb: 180, volumeLb: 900, revisionMs: t0 + 60_000 }),
          set(light, sid, {
            exerciseId: prExerciseId,
            weightLb: 100,
            volumeLb: 500,
            timestamp: new Date(t0 + 120_000).toISOString(),
            revisionMs: t0 + 120_000,
          }),
        ],
        personalRecords: [{ id: randomUUID(), userId, exerciseId: prExerciseId, oneRepMaxEst: 210, maxWeightLb: 180 }],
      });
      expect(await workingMaxWeightLb(prisma, userId, prExerciseId)).toBe(180);

      // Lowered on a kiosk: the record stays 180, the working weight follows the set.
      await push({ setLogs: [set(heavy, sid, { exerciseId: prExerciseId, weightLb: 140, volumeLb: 700, revisionMs: t0 + 200_000 })] });
      expect((await prisma.personalRecord.findFirstOrThrow({ where: { userId, exerciseId: prExerciseId } })).maxWeightLb).toBe(180);
      expect(await workingMaxWeightLb(prisma, userId, prExerciseId)).toBe(140);

      // Deleted: the next live set counts.
      await push({
        setLogs: [set(heavy, sid, { exerciseId: prExerciseId, weightLb: 140, volumeLb: 700, revisionMs: t0 + 300_000, deletedAtMs: t0 + 300_000 })],
      });
      expect(await workingMaxWeightLb(prisma, userId, prExerciseId)).toBe(100);

      // Every set deleted: no record, so the overload hint starts at its default, not 85% of 180.
      await push({
        setLogs: [set(light, sid, {
          exerciseId: prExerciseId,
          weightLb: 100,
          volumeLb: 500,
          timestamp: new Date(t0 + 120_000).toISOString(),
          revisionMs: t0 + 300_000,
          deletedAtMs: t0 + 300_000,
        })],
      });
      expect(await workingMaxWeightLb(prisma, userId, prExerciseId)).toBeNull();
      const overload = (await (await fetch(`${baseUrl}/api/overload/${userId}/${prExerciseId}`)).json()) as {
        recommendedWeightLb: number;
      };
      expect(overload.recommendedWeightLb).toBe(45);

      // A record with no sets here (seeded, or synced without them) still counts.
      await prisma.personalRecord.create({ data: { userId, exerciseId: seededExerciseId, oneRepMaxEst: 120, maxWeightLb: 100 } });
      expect(await workingMaxWeightLb(prisma, userId, seededExerciseId)).toBe(100);
      const seeded = (await (await fetch(`${baseUrl}/api/overload/${userId}/${seededExerciseId}`)).json()) as {
        recommendedWeightLb: number;
      };
      expect(seeded.recommendedWeightLb).toBe(85);

      // A 0-rep set logged as such never earned a record, so it doesn't hide the stored one.
      await push({
        sessions: [session(sid, { revisionMs: t0 + 300_000 })],
        setLogs: [set(`edit-sync-pr-zero-${stamp}`, sid, { exerciseId: seededExerciseId, weightLb: 150, repsCompleted: 0, volumeLb: 0, revisionMs: t0 + 60_000 })],
      });
      expect(await workingMaxWeightLb(prisma, userId, seededExerciseId)).toBe(100);
    } finally {
      await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds.filter((id) => id.includes('-pr-')) } } }).catch(() => {});
      await prisma.exercise.deleteMany({ where: { id: { in: [prExerciseId, seededExerciseId] } } }).catch(() => {});
    }
  });

  it("/api/prs gives the browser's weight preset the live record, not a deleted set's weight", async () => {
    const prExerciseId = randomUUID();
    await prisma.exercise.create({ data: { id: prExerciseId, name: `Edit Sync Dip ${stamp}`, muscleGroup: 'Chest' } });
    const prsFor = async () =>
      ((await (await fetch(`${baseUrl}/api/prs/${userId}`)).json()) as { exerciseId: string; maxWeightLb: number }[]).filter(
        (pr) => pr.exerciseId === prExerciseId,
      );
    try {
      const sid = newSession('prs');
      const heavy = `edit-sync-prs-heavy-${stamp}`;
      const light = `edit-sync-prs-light-${stamp}`;
      await push({
        sessions: [session(sid, { revisionMs: t0 })],
        setLogs: [
          set(heavy, sid, { exerciseId: prExerciseId, weightLb: 150, volumeLb: 750, revisionMs: t0 + 60_000 }),
          set(light, sid, { exerciseId: prExerciseId, weightLb: 100, volumeLb: 500, revisionMs: t0 + 60_000 }),
        ],
        personalRecords: [{ id: randomUUID(), userId, exerciseId: prExerciseId, oneRepMaxEst: 175, maxWeightLb: 150 }],
      });
      expect((await prsFor()).map((pr) => pr.maxWeightLb)).toEqual([150]);

      // The heaviest set deleted on a kiosk: the stored record stays 150, /api/prs follows the live sets.
      await push({
        setLogs: [set(heavy, sid, { exerciseId: prExerciseId, weightLb: 150, volumeLb: 750, revisionMs: t0 + 300_000, deletedAtMs: t0 + 300_000 })],
      });
      expect((await prisma.personalRecord.findFirstOrThrow({ where: { userId, exerciseId: prExerciseId } })).maxWeightLb).toBe(150);
      expect((await prsFor()).map((pr) => pr.maxWeightLb)).toEqual([100]);

      // Every set deleted: no record to preset from.
      await push({
        setLogs: [set(light, sid, { exerciseId: prExerciseId, weightLb: 100, volumeLb: 500, revisionMs: t0 + 300_000, deletedAtMs: t0 + 300_000 })],
      });
      expect(await prsFor()).toEqual([]);
    } finally {
      await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds.filter((id) => id.includes('-prs-')) } } }).catch(() => {});
      await prisma.personalRecord.deleteMany({ where: { exerciseId: prExerciseId } }).catch(() => {});
      await prisma.exercise.deleteMany({ where: { id: prExerciseId } }).catch(() => {});
    }
  });

  it('a REST-logged set re-totals the workout from its live sets in the same transaction', async () => {
    const sid = newSession('rest-total');
    const del = t0 + 400_000;
    await push({
      sessions: [session(sid, { revisionMs: t0 })],
      setLogs: [
        set(`edit-sync-rest-live-${stamp}`, sid, { revisionMs: t0 + 60_000 }),
        set(`edit-sync-rest-dead-${stamp}`, sid, { revisionMs: del, deletedAtMs: del }),
      ],
    });
    // A stale stored total (e.g. one a racing write left) is replaced, not incremented.
    await prisma.workoutSession.update({ where: { id: sid }, data: { totalVolume: 9999 } });
    const res = await fetch(`${baseUrl}/api/sessions/${sid}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ exerciseId, setNumber: 3, weightLb: 50, repsCompleted: 4 }),
    });
    expect(res.status).toBe(201);
    expect(((await res.json()) as { totalVolume: number }).totalVolume).toBe(700);
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).totalVolume).toBe(700);
  });

  it('stores and returns whole-millisecond marks and revisions, since kiosks decode them as integers', async () => {
    const sid = newSession('fraction');
    const a = `edit-sync-fraction-${stamp}`;
    await push({
      sessions: [session(sid, { revisionMs: t0 + 0.7, deletedAtMs: t0 + 0.7 })],
      setLogs: [set(a, sid, { revisionMs: t0 + 60_000.9, deletedAtMs: t0 + 60_000.9 })],
    });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({
      revisionMs: t0 + 60_000,
      deletedAtMs: t0 + 60_000,
    });
    // A fractional value stored before this check still goes out whole.
    await prisma.setLog.update({ where: { id: a }, data: { revisionMs: t0 + 60_000.5 } });
    const body = (await (await fetch(`${baseUrl}/api/sync/pull?since=0`)).json()) as {
      sessions: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
      setLogs: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
    };
    expect(body.sessions.find((x) => x.id === sid)).toMatchObject({ deletedAtMs: t0, revisionMs: t0 });
    expect(body.setLogs.find((x) => x.id === a)).toMatchObject({ deletedAtMs: t0 + 60_000, revisionMs: t0 + 60_000 });
  });

  it("saturates marks and revisions at year 9999, where a kiosk's +1 repair of a saturated row still wins", async () => {
    const sid = newSession('range');
    const a = `edit-sync-range-${stamp}`;
    for (const bad of [Number.MAX_SAFE_INTEGER + 2, 1e300]) {
      const res = await fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'tonal-edit-test',
          sessions: [session(sid, { revisionMs: t0 })],
          setLogs: [set(a, sid, { revisionMs: bad, deletedAtMs: bad })],
        }),
      });
      expect(res.status).toBe(400);
    }
    expect(await prisma.workoutSession.findUnique({ where: { id: sid } })).toBeNull();

    // The largest exact value is accepted and stored capped.
    await push({
      sessions: [session(sid, { revisionMs: Number.MAX_SAFE_INTEGER, deletedAtMs: Number.MAX_SAFE_INTEGER })],
      setLogs: [set(a, sid, { revisionMs: Number.MAX_SAFE_INTEGER, deletedAtMs: Number.MAX_SAFE_INTEGER })],
    });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({
      revisionMs: MAX_HISTORY_MS,
      deletedAtMs: MAX_HISTORY_MS,
    });
    expect(await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).toMatchObject({
      revisionMs: MAX_HISTORY_MS,
      deletedAtMs: MAX_HISTORY_MS,
    });

    // A kiosk pulls the cap, keeps its workout in progress (revision + 1) and pushes it back: accepted,
    // saturated back to the ceiling, where an equal revision wins, so both deletion marks clear.
    const pulled = (await (await fetch(`${baseUrl}/api/sync/pull?since=0`)).json()) as {
      sessions: Array<{ id: string; revisionMs: number }>;
      setLogs: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
    };
    expect(pulled.setLogs.find((x) => x.id === a)).toMatchObject({ deletedAtMs: MAX_HISTORY_MS, revisionMs: MAX_HISTORY_MS });
    const bumped = pulled.sessions.find((x) => x.id === sid)!.revisionMs + 1;
    await push({
      sessions: [session(sid, { revisionMs: bumped, deletedAtMs: null })],
      setLogs: [set(a, sid, { revisionMs: bumped, deletedAtMs: null })],
    });
    expect(await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).toMatchObject({
      revisionMs: MAX_HISTORY_MS,
      deletedAtMs: null,
    });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).toMatchObject({
      revisionMs: MAX_HISTORY_MS,
      deletedAtMs: null,
    });
    const repulled = (await (await fetch(`${baseUrl}/api/sync/pull?since=0`)).json()) as {
      sessions: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
    };
    expect(repulled.sessions.find((x) => x.id === sid)).toMatchObject({ deletedAtMs: null, revisionMs: MAX_HISTORY_MS });

    // Again from the ceiling: a second repair (an ordinary client at exactly the ceiling) also wins.
    await push({ setLogs: [set(a, sid, { revisionMs: MAX_HISTORY_MS, deletedAtMs: MAX_HISTORY_MS })] });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).deletedAtMs).toBe(MAX_HISTORY_MS);
    await push({ setLogs: [set(a, sid, { revisionMs: MAX_HISTORY_MS + 1, deletedAtMs: null })] });
    expect((await prisma.setLog.findUniqueOrThrow({ where: { id: a } })).deletedAtMs).toBeNull();

    // A value stored some other way, past the ceiling, still goes out capped, and still deleted.
    await prisma.setLog.update({ where: { id: a }, data: { revisionMs: 1e300, deletedAtMs: 1e300 } });
    const body = (await (await fetch(`${baseUrl}/api/sync/pull?since=0`)).json()) as {
      setLogs: Array<{ id: string; deletedAtMs: number | null; revisionMs: number }>;
    };
    expect(body.setLogs.find((x) => x.id === a)).toMatchObject({ deletedAtMs: MAX_HISTORY_MS, revisionMs: MAX_HISTORY_MS });
  });

  it('a synced deletion of the active workout turns the weight off and ends it here without a completion event; another active one stays', async () => {
    const completions = vi.spyOn(homeAssistantBus, 'publishSessionEvent');
    try {
      const start = async () => {
        const res = await fetch(`${baseUrl}/api/sessions`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId }),
        });
        expect(res.status).toBe(201);
        const id = ((await res.json()) as { id: string }).id;
        sessionIds.push(id);
        return id;
      };
      const markDeleted = (id: string, revisionMs: number) =>
        push({ sessions: [session(id, { completedAt: null, revisionMs, deletedAtMs: revisionMs })] });

      // A deletion of another workout leaves the active one (and its weight) alone.
      const disablesBefore = motorDisables;
      const active = await start();
      sessionCoordinator.setRestTimer(Date.now() + 60_000);
      const other = newSession('not-active');
      await push({ sessions: [session(other, { revisionMs: t0 })] });
      await markDeleted(other, stamp);
      expect(sessionCoordinator.getState()).toMatchObject({ activeSessionId: active });
      expect(motorDisables).toBe(disablesBefore);

      // Deleting the active workout turns the weight off, then clears it and its rest timer.
      await markDeleted(active, Date.now() + 1_000);
      expect(sessionCoordinator.getState()).toMatchObject({ activeSessionId: null, activeExerciseId: null, restTimerEndsAt: null });
      await vi.waitFor(() => expect(motorDisables).toBe(disablesBefore + 1));

      // REST completion of a deleted workout the coordinator still names as active: 404, and cleared.
      const stale = await start();
      await prisma.workoutSession.update({ where: { id: stale }, data: { deletedAtMs: stamp } });
      sessionCoordinator.setRestTimer(Date.now() + 60_000);
      const res = await fetch(`${baseUrl}/api/sessions/${stale}/complete`, { method: 'POST' });
      expect(res.status).toBe(404);
      expect(sessionCoordinator.getState()).toMatchObject({ activeSessionId: null, restTimerEndsAt: null });
      await vi.waitFor(() => expect(motorDisables).toBe(disablesBefore + 2));

      expect(completions.mock.calls.filter(([event]) => event === 'workout_completed')).toEqual([]);
    } finally {
      completions.mockRestore();
    }
  });

  it('a refused WEIGHT OFF is logged loudly, and the deleted workout still stops being active', async () => {
    const errors = vi.spyOn(console, 'error').mockImplementation(() => {});
    daemonRefuses = true;
    try {
      const res = await fetch(`${baseUrl}/api/sessions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId }),
      });
      const active = ((await res.json()) as { id: string }).id;
      sessionIds.push(active);
      const before = motorDisables;
      const del = Date.now() + 1_000;
      await push({ sessions: [session(active, { completedAt: null, revisionMs: del, deletedAtMs: del })] });
      expect(sessionCoordinator.getState().activeSessionId).toBeNull();
      await vi.waitFor(() => {
        expect(motorDisables).toBe(before + 1);
        expect(errors.mock.calls.some(([m]) => /WEIGHT OFF: daemon HTTP disable answered 500/.test(String(m)))).toBe(true);
      });
    } finally {
      daemonRefuses = false;
      errors.mockRestore();
    }
  });

  it("a set request that finishes after a sync deletion ended its workout doesn't start a rest timer for it", () => {
    const ended = `edit-sync-ended-${stamp}`;
    const next = `edit-sync-next-${stamp}`;
    sessionCoordinator.setActiveSession(ended);
    sessionCoordinator.setRestTimer(null);
    // The set committed while the workout was live; then a sync deletion ended it here.
    expect(sessionCoordinator.clearActiveSessionIf(ended)).toBe(true);
    // The original request now reaches its rest-timer step.
    sessionCoordinator.setRestTimerFor(ended, Date.now() + 60_000);
    expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
    // Another workout's set still starts its timer.
    sessionCoordinator.setActiveSession(next);
    const endsAt = Date.now() + 60_000;
    sessionCoordinator.setRestTimerFor(next, endsAt);
    expect(sessionCoordinator.getState().restTimerEndsAt).toBe(endsAt);
    sessionCoordinator.setActiveSession(null, null);
    sessionCoordinator.setRestTimer(null);
  });

  it('REST completion completes a live workout with only its live sets', async () => {
    const sid = newSession('complete');
    const del = t0 + 500_000;
    await push({
      sessions: [session(sid, { completedAt: null, revisionMs: t0 })],
      setLogs: [
        set(`edit-sync-complete-live-${stamp}`, sid, { revisionMs: t0 + 60_000 }),
        set(`edit-sync-complete-dead-${stamp}`, sid, { revisionMs: del, deletedAtMs: del }),
      ],
    });
    const res = await fetch(`${baseUrl}/api/sessions/${sid}/complete`, { method: 'POST' });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { completedAt: string | null; setLogs: Array<{ id: string }> };
    expect(body.completedAt).not.toBeNull();
    expect(body.setLogs.map((l) => l.id)).toEqual([`edit-sync-complete-live-${stamp}`]);
    expect((await fetch(`${baseUrl}/api/sessions/no-such-${stamp}/complete`, { method: 'POST' })).status).toBe(404);
  });
});
