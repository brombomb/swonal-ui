import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { homeAssistantBus } from '../src/server/integrations/homeAssistantBus';
import { getWorkoutHistory } from '../src/server/services/workoutHistory';
import { ensureSetLogColumns } from '../src/server/services/schemaUpgrade';
import {
  assistedColumns,
  clampAssistedReps,
  clampAssistedVolumeLb,
  clampStoredAssistedVolumeLb,
  setVolumeLb,
  syncedAssistedColumns,
} from '../src/server/setVolume';
import { estimateOneRepMaxLb } from '../src/server/utils/units';

const ASSISTED_COLUMNS = ['assistedReps', 'assistedVolumeLb'];

describe('setVolume (same rules as the kiosk SetVolume)', () => {
  it('volume is full reps x weight plus the lighter reps volume, capped at their reps x weight', () => {
    expect(setVolumeLb(100, 8)).toBe(800);
    expect(setVolumeLb(100, 8, 12, 960)).toBe(1760);
    // Each part rounds to 0.1 lb, a tie up; a set's volume stays on the 0.1 lb grid.
    expect(setVolumeLb(33.73, 3, 1, 50)).toBeCloseTo(101.2 + 33.7, 9);
    expect(setVolumeLb(20, 1, 1, 14.25)).toBeCloseTo(20 + 14.3, 9);
    expect(setVolumeLb(100, 0, 5, null)).toBe(0);
    // Lighter reps beyond the 500-rep cap (full reps edited up) don't count.
    expect(setVolumeLb(100, 495, 12, 960)).toBe(49_500 + 500);
  });

  it('lighter reps stay within what the rep cap leaves; their volume needs a count', () => {
    expect([clampAssistedReps(null, 8), clampAssistedReps(12, 8), clampAssistedReps(-1, 8)]).toEqual([null, 12, 0]);
    expect([clampAssistedReps(12, 495), clampAssistedReps(12, 500), clampAssistedReps(12, 600)]).toEqual([5, 0, 0]);
    expect(clampAssistedVolumeLb(100, null, 300)).toBeNull();
    expect(clampAssistedVolumeLb(100, 3, null)).toBeNull();
    expect(clampAssistedVolumeLb(100, 3, Number.NaN)).toBeNull();
    expect([clampAssistedVolumeLb(100, 3, 250), clampAssistedVolumeLb(100, 3, 1000), clampAssistedVolumeLb(100, 3, -5)]).toEqual([
      250, 300, 0,
    ]);
    expect(assistedColumns(100, 495, { assistedReps: 12, assistedVolumeLb: 1200 })).toEqual({
      assistedReps: 5,
      assistedVolumeLb: 500,
    });
    expect(assistedColumns(100, 8, {})).toEqual({ assistedReps: null, assistedVolumeLb: null });
    // A synced set's volume is capped by its reps x 200 lb, not its weight (a peer may have edited it).
    expect(clampStoredAssistedVolumeLb(12, 960)).toBe(960);
    expect(clampStoredAssistedVolumeLb(3, 1000)).toBe(600);
    // Stored as sent, each bounded alone: readers count only what the 500-rep cap leaves.
    expect(syncedAssistedColumns({ assistedReps: 600, assistedVolumeLb: 99_999 })).toEqual({
      assistedReps: 500,
      assistedVolumeLb: 99_999,
    });
  });
});

describe('SetLog lighter-rep columns on an existing database', () => {
  let tempDir: string;
  let oldDb: PrismaClient;

  beforeAll(() => {
    // A copy of this file's seeded database with the columns dropped = a database from before them.
    const src = process.env.DATABASE_URL!.slice('file:'.length);
    tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-assisted-'));
    const copy = path.join(tempDir, 'old.db');
    fs.copyFileSync(src, copy);
    oldDb = new PrismaClient({ datasources: { db: { url: `file:${copy}` } } });
  });

  afterAll(async () => {
    await oldDb.$disconnect();
    fs.rmSync(tempDir, { recursive: true, force: true });
  });

  it('adds the columns once and leaves an old set unchanged, not measured', async () => {
    const ex = await oldDb.exercise.findFirstOrThrow({ where: { deletedAt: null } });
    await oldDb.workoutSession.create({ data: { id: 'old-sess', userId: DEFAULT_USERS.USER_ONE_ID, totalVolume: 2000 } });
    await oldDb.setLog.create({
      data: { id: 'old-set', sessionId: 'old-sess', exerciseId: ex.id, setNumber: 1, mode: 'burnout', weightLb: 100, repsCompleted: 20, volumeLb: 2000 },
    });
    for (const col of ASSISTED_COLUMNS) await oldDb.$executeRawUnsafe(`ALTER TABLE "SetLog" DROP COLUMN "${col}"`);
    const before = await oldDb.$queryRawUnsafe<Array<Record<string, unknown>>>(`SELECT * FROM "SetLog" WHERE id = 'old-set'`);

    const log = vi.fn();
    expect(await ensureSetLogColumns(oldDb, log)).toEqual(ASSISTED_COLUMNS);
    expect(await ensureSetLogColumns(oldDb, log)).toEqual([]);

    const after = await oldDb.$queryRawUnsafe<Array<Record<string, unknown>>>(`SELECT * FROM "SetLog" WHERE id = ?`, 'old-set');
    for (const [k, v] of Object.entries(before[0])) expect(after[0][k]).toEqual(v);
    expect(await oldDb.setLog.findUniqueOrThrow({ where: { id: 'old-set' } })).toMatchObject({
      repsCompleted: 20,
      volumeLb: 2000,
      assistedReps: null,
      assistedVolumeLb: null,
    });
  });
});

describe('SetLog lighter reps through the API, sync and exports', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let exerciseId: string;
  const userId = DEFAULT_USERS.USER_ONE_ID;
  const sessionIds: string[] = [];
  const stamp = Date.now();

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

  async function postSet(sessionId: string, extra: Record<string, unknown>) {
    return fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, exerciseId, setNumber: 1, mode: 'burnout', weightLb: 100, repsCompleted: 8, restSeconds: 0, ...extra }),
    });
  }

  async function logSet(sessionId: string, extra: Record<string, unknown>) {
    const res = await postSet(sessionId, extra);
    expect(res.status).toBe(201);
    return (await res.json()) as { setLog: Record<string, unknown>; totalVolume: number };
  }

  async function push(setLogs: Array<Record<string, unknown>>, sessionId: string) {
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-assisted',
        sessions: [
          {
            id: sessionId,
            userId,
            templateId: null,
            startedAt: new Date(stamp - 600_000).toISOString(),
            completedAt: new Date(stamp).toISOString(),
            totalVolume: 0,
            updatedAtMs: stamp,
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
      mode: 'burnout',
      modifierPct: 0,
      weightLb: 100,
      repsCompleted: 8,
      volumeLb: 1760,
      timestamp: new Date(stamp - 300_000).toISOString(),
      updatedAtMs: stamp - 300_000,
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

  it('keeps a pushed set\'s timing and gives it back, junk as not measured', async () => {
    const sid = await newSession();
    const light = { weightLb: 5, repsCompleted: 1, volumeLb: 5 }; // no record for the tests after it
    const timingJson = JSON.stringify({ workSec: 32, breakSec: 48.5, plannedBreakSec: 45, breakKind: 'rest' });
    await push([syncSet(`${sid}-t1`, sid, { ...light, timingJson }), syncSet(`${sid}-t2`, sid, { ...light, timingJson: 'junk' }), syncSet(`${sid}-t3`, sid, light)], sid);
    const res = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    const pulled = ((await res.json()) as { setLogs: Array<{ id: string; timingJson: string | null }> }).setLogs;
    const of = (n: number) => pulled.find((l) => l.id === `${sid}-t${n}`)?.timingJson;
    expect(JSON.parse(of(1)!)).toMatchObject({ workSec: 32, breakSec: 48.5, plannedBreakSec: 45, breakKind: 'rest' });
    expect([of(2), of(3)]).toEqual([null, null]);
    // Sent again: fills one stored without, never replaces one
    const later = JSON.stringify({ workSec: 20 });
    await push([syncSet(`${sid}-t1`, sid, { ...light, timingJson: later }), syncSet(`${sid}-t3`, sid, { ...light, timingJson: later })], sid);
    const stored = await prisma.setLog.findMany({ where: { sessionId: sid }, orderBy: { id: 'asc' }, select: { timingJson: true } });
    expect(stored.map((s) => (s.timingJson ? JSON.parse(s.timingJson).workSec : null))).toEqual([32, null, 20]);
    const history = await getWorkoutHistory({ userId, limit: 50 });
    expect(JSON.stringify(history)).toContain('"timing":{"workSec":32,"breakSec":48.5,"plannedBreakSec":45,"breakKind":"rest"}');
  });

  it('saves a set whose weight changed partway at its lightest, with the volume lifted, and never a false record', async () => {
    const sid = await newSession();
    await prisma.personalRecord.deleteMany({ where: { userId, exerciseId } });
    const weightParts = [{ weightLb: 30, reps: 4 }, { weightLb: 35, reps: 8 }];
    const { setLog, totalVolume } = (await logSet(sid, { mode: 'standard', weightLb: 35, repsCompleted: 12, weightParts })) as {
      setLog: { id: string; weightLb: number; volumeLb: number };
      totalVolume: number;
    };
    expect([setLog.weightLb, setLog.volumeLb, totalVolume]).toEqual([30, 400, 400]);
    expect(await prisma.personalRecord.findUniqueOrThrow({ where: { userId_exerciseId: { userId, exerciseId } } })).toMatchObject({
      maxWeightLb: 30,
      oneRepMaxEst: estimateOneRepMaxLb(30, 12),
    });
    const parts = '"parts":[{"weight":30,"reps":4},{"weight":35,"reps":8}]';
    expect(JSON.stringify(await getWorkoutHistory({ userId, limit: 50 }))).toContain(parts);
    // Edited since: the parts no longer say what it is
    await prisma.setLog.update({ where: { id: setLog.id }, data: { repsCompleted: 10 } });
    expect(JSON.stringify(await getWorkoutHistory({ userId, limit: 50 }))).not.toContain(parts);
    await prisma.personalRecord.deleteMany({ where: { userId, exerciseId } });
    await prisma.setLog.delete({ where: { id: setLog.id } });
  });

  it('saves lighter reps apart, counts their volume, and keeps the record on full reps', async () => {
    const publish = vi.spyOn(homeAssistantBus, 'publishSessionEvent');
    try {
      await prisma.personalRecord.deleteMany({ where: { userId, exerciseId } });
      const sid = await newSession();
      const { setLog, totalVolume, newPr } = (await logSet(sid, { assistedReps: 12, assistedVolumeLb: 960 })) as {
        setLog: Record<string, unknown>;
        totalVolume: number;
        newPr: boolean;
      };
      expect(setLog).toMatchObject({ repsCompleted: 8, assistedReps: 12, assistedVolumeLb: 960, volumeLb: 1760 });
      expect(totalVolume).toBe(1760);
      // The record is the 8 full reps' 1RM, never 20 reps at 100 lb.
      expect(newPr).toBe(true);
      expect((await prisma.personalRecord.findUniqueOrThrow({ where: { userId_exerciseId: { userId, exerciseId } } })).oneRepMaxEst).toBe(
        estimateOneRepMaxLb(100, 8)
      );
      expect(await prisma.setLog.findUniqueOrThrow({ where: { id: setLog.id as string } })).toMatchObject({
        repsCompleted: 8,
        assistedReps: 12,
        assistedVolumeLb: 960,
        volumeLb: 1760,
      });
      const event = publish.mock.calls.find(([type]) => type === 'set_logged')?.[1] as Record<string, unknown>;
      expect(event).toMatchObject({ repsCompleted: 8, volumeLb: 1760 });
    } finally {
      publish.mockRestore();
    }
  });

  it('a set with no full reps saves its lighter reps and volume and sets no record', async () => {
    const sid = await newSession();
    const res = (await logSet(sid, { repsCompleted: 0, assistedReps: 5, assistedVolumeLb: 400 })) as { setLog: Record<string, unknown>; newPr: boolean };
    expect(res.setLog).toMatchObject({ repsCompleted: 0, assistedReps: 5, assistedVolumeLb: 400, volumeLb: 400 });
    expect(res.newPr).toBe(false);
  });

  it('accepts a set without the fields (older clients) and clamps out-of-range lighter values', async () => {
    const sid = await newSession();
    expect((await logSet(sid, {})).setLog).toMatchObject({ assistedReps: null, assistedVolumeLb: null, volumeLb: 800 });
    expect((await logSet(sid, { assistedReps: null, assistedVolumeLb: null })).setLog).toMatchObject({ assistedReps: null, volumeLb: 800 });
    // 495 full reps leave room for 5 lighter ones, at most 5 x 100 lb.
    expect((await logSet(sid, { repsCompleted: 495, assistedReps: 12, assistedVolumeLb: 1200 })).setLog).toMatchObject({
      assistedReps: 5,
      assistedVolumeLb: 500,
      volumeLb: 50_000,
    });
    expect((await logSet(sid, { assistedVolumeLb: 300 })).setLog).toMatchObject({ assistedReps: null, assistedVolumeLb: null, volumeLb: 800 });
    expect((await postSet(sid, { assistedReps: -1 })).status).toBe(400);
    expect((await postSet(sid, { assistedReps: 1.5 })).status).toBe(400);
    expect((await postSet(sid, { assistedVolumeLb: -5, assistedReps: 2 })).status).toBe(400);
  });

  it('sync push stores them, pull and restore-bundle return them, and an old payload is accepted', async () => {
    const sid = `assisted-sync-sess-${stamp}`;
    sessionIds.push(sid);
    const withSplit = `assisted-sync-a-${stamp}`;
    const oldPeer = `assisted-sync-b-${stamp}`;
    const outOfRange = `assisted-sync-c-${stamp}`;
    const overVolume = `assisted-sync-d-${stamp}`;
    const pushed = await push(
      [
        syncSet(withSplit, sid, { assistedReps: 12, assistedVolumeLb: 960 }),
        syncSet(oldPeer, sid, { volumeLb: 800 }),
        // Clamped as the kiosk clamps a pulled set (490 lighter reps fit beside 10 full ones); a value
        // that isn't a number is stored as null, never failing the push.
        syncSet(outOfRange, sid, { repsCompleted: 10, volumeLb: 1000, assistedReps: 600, assistedVolumeLb: 'lots' }),
        // A synced volume is capped by its reps x 200 lb (as the kiosk stores it), not the set's weight.
        syncSet(overVolume, sid, { weightLb: 50, volumeLb: 1000, assistedReps: 3, assistedVolumeLb: 1000 }),
      ],
      sid
    );
    expect(pushed.acceptedCounts.setLogs).toBe(4);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: withSplit } })).toMatchObject({ assistedReps: 12, assistedVolumeLb: 960, volumeLb: 1760 });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: oldPeer } })).toMatchObject({ assistedReps: null, assistedVolumeLb: null });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: outOfRange } })).toMatchObject({ assistedReps: 500, assistedVolumeLb: null });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: overVolume } })).toMatchObject({ assistedReps: 3, assistedVolumeLb: 600 });

    type Wire = { setLogs: Array<Record<string, unknown>> };
    const pull = (await (await fetch(`${baseUrl}/api/sync/pull`)).json()) as Wire;
    expect(pull.setLogs.find((l) => l.id === withSplit)).toMatchObject({ assistedReps: 12, assistedVolumeLb: 960 });
    expect(pull.setLogs.find((l) => l.id === oldPeer)).toMatchObject({ assistedReps: null, assistedVolumeLb: null });
    const bundle = (await (await fetch(`${baseUrl}/api/sync/restore-bundle`, { method: 'POST' })).json()) as Wire;
    expect(bundle.setLogs.find((l) => l.id === withSplit)).toMatchObject({ assistedReps: 12, assistedVolumeLb: 960 });

    // An existing set's columns aren't changed by a later push of the same set (only an insert writes
    // them; filling them would also need the set's volume recomputed on every peer).
    await push(
      [
        syncSet(oldPeer, sid, { volumeLb: 1100, assistedReps: 4, assistedVolumeLb: 300 }),
        syncSet(withSplit, sid, { assistedReps: 2, assistedVolumeLb: 80 }),
      ],
      sid
    );
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: oldPeer } })).toMatchObject({ assistedReps: null, assistedVolumeLb: null, volumeLb: 800 });
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: withSplit } })).toMatchObject({ assistedReps: 12, assistedVolumeLb: 960 });
    // An edit (newer revision) is applied, with the volume it sent, and still leaves the stored columns alone.
    await push([syncSet(withSplit, sid, { weightLb: 90, volumeLb: 1680, assistedReps: 2, assistedVolumeLb: 80, revisionMs: stamp + 60_000 })], sid);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id: withSplit } })).toMatchObject({
      weightLb: 90,
      volumeLb: 1680,
      revisionMs: stamp + 60_000,
      assistedReps: 12,
      assistedVolumeLb: 960,
    });
  });

  it("an edit from a peer without the columns keeps the stored lighter reps' volume", async () => {
    const sid = `assisted-edit-sess-${stamp}`;
    sessionIds.push(sid);
    const id = `assisted-edit-set-${stamp}`;
    await push([syncSet(id, sid, { assistedReps: 12, assistedVolumeLb: 960, revisionMs: stamp - 300_000 })], sid);
    // An older kiosk edited the weight to 90 lb and recomputed the volume as weight x reps only.
    await push([syncSet(id, sid, { weightLb: 90, volumeLb: 720, revisionMs: stamp })], sid);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id } })).toMatchObject({
      weightLb: 90,
      volumeLb: 720 + 960,
      assistedReps: 12,
      assistedVolumeLb: 960,
    });
    // A lower weight caps the lighter reps' volume at 12 x 50 lb when the set's volume is recomputed.
    await push([syncSet(id, sid, { weightLb: 50, volumeLb: 400, revisionMs: stamp + 1_000 })], sid);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id } })).toMatchObject({ volumeLb: 400 + 600, assistedVolumeLb: 960 });
    expect((await prisma.workoutSession.findUniqueOrThrow({ where: { id: sid } })).totalVolume).toBe(1000);
    // An older peer raised the reps to 495: only 5 lighter reps still fit under the 500-rep cap, so the
    // volume counts at most 5 x 50 lb of them (the stored columns stay).
    await push([syncSet(id, sid, { weightLb: 50, repsCompleted: 495, volumeLb: 24_750, revisionMs: stamp + 1_500 })], sid);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id } })).toMatchObject({
      volumeLb: 24_750 + 250,
      assistedReps: 12,
      assistedVolumeLb: 960,
    });
    // Exports show the lighter reps the volume counts.
    const csvRow = (await (await fetch(`${baseUrl}/api/export/sessions.csv?userId=${userId}`)).text()).split('\n').find((line) => line.includes(sid));
    expect(csvRow?.endsWith(',5,250,')).toBe(true);
    // A peer that knows the columns sends the volume it counted with them: kept as sent.
    await push([syncSet(id, sid, { weightLb: 100, volumeLb: 1759.9, assistedReps: 12, assistedVolumeLb: 960, revisionMs: stamp + 2_000 })], sid);
    expect(await prisma.setLog.findUniqueOrThrow({ where: { id } })).toMatchObject({ weightLb: 100, volumeLb: 1759.9 });
  });

  it('exports add the lighter reps after the columns each set had before', async () => {
    const sid = await newSession();
    await logSet(sid, { assistedReps: 12, assistedVolumeLb: 960 });
    await logSet(sid, { setNumber: 2, mode: 'standard' });

    const csv = (await (await fetch(`${baseUrl}/api/export/sessions.csv?userId=${userId}`)).text()).split('\n');
    expect(csv[0].endsWith(',Timestamp,AssistedReps,AssistedVolume(LB),Side')).toBe(true);
    const rows = csv.filter((line) => line.includes(sid));
    expect(rows[0].endsWith(',12,960,')).toBe(true);
    expect(rows[1].endsWith('",,,')).toBe(true);

    type Export = { sessions: Array<{ id: string; sets: Array<Record<string, unknown>> }> };
    const json = (await (await fetch(`${baseUrl}/api/export/sessions.json?userId=${userId}`)).json()) as Export;
    const sets = json.sessions.find((s) => s.id === sid)!.sets;
    expect(Object.keys(sets[0]).slice(-2)).toEqual(['assistedReps', 'assistedVolume']);
    expect(sets[0]).toMatchObject({ assistedReps: 12, assistedVolume: 960, volume: 1760 });
    expect(sets[1]).toMatchObject({ assistedReps: null, assistedVolume: null });

    // After an edit to 50 lb the export shows the lighter volume the set's volume counts (12 x 50).
    await prisma.setLog.updateMany({ where: { sessionId: sid, setNumber: 1 }, data: { weightLb: 50 } });
    const edited = (await (await fetch(`${baseUrl}/api/export/sessions.csv?userId=${userId}`)).text()).split('\n').filter((line) => line.includes(sid));
    expect(edited[0].endsWith(',12,600,')).toBe(true);
    const editedJson = (await (await fetch(`${baseUrl}/api/export/sessions.json?userId=${userId}`)).json()) as Export;
    expect(editedJson.sessions.find((s) => s.id === sid)!.sets[0]).toMatchObject({ assistedVolume: 600 });
  });
});
