import crypto from 'crypto';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ensureSetLogColumns } from '../src/server/services/schemaUpgrade';
import {
  formatTut,
  MAX_TUT_SECONDS,
  MAX_TUT_TICK_DELTA_MS,
  sumTutSeconds,
  TimeUnderTensionTracker,
} from '../src/client/src/utils/timeUnderTension';

describe('TimeUnderTensionTracker & formatters', () => {
  it('accumulates engaged telemetry ticks including the final disengage frame', () => {
    const tracker = new TimeUnderTensionTracker();
    expect(tracker.elapsedSeconds()).toBeNull();

    // Disengaged frames before engage do not accumulate
    tracker.recordTelemetry(false, 1000);
    tracker.recordTelemetry(false, 1500);
    expect(tracker.elapsedSeconds()).toBeNull();

    // Engaged from t=2000 to t=6200 (4200 ms -> 4s), including disengage at t=6200
    tracker.recordTelemetry(true, 2000);
    tracker.recordTelemetry(true, 3000);
    tracker.recordTelemetry(true, 4500);
    tracker.recordTelemetry(true, 6000);
    tracker.recordTelemetry(false, 6200);
    expect(tracker.elapsedSeconds()).toBe(4);

    // Subsequent disengaged ticks do not add time
    tracker.recordTelemetry(false, 9000);
    expect(tracker.elapsedSeconds()).toBe(4);

    // Re-engaging within the same set continues accumulating
    tracker.recordTelemetry(true, 10000);
    tracker.recordTelemetry(true, 11000);
    tracker.recordTelemetry(false, 11800); // +1800ms -> 6000ms total -> 6s
    expect(tracker.elapsedSeconds()).toBe(6);

    tracker.reset();
    expect(tracker.elapsedSeconds()).toBeNull();
  });

  it('clamps individual tick gaps to MAX_TUT_TICK_DELTA_MS and rounds tiny positive tension to 1s', () => {
    const tracker = new TimeUnderTensionTracker();
    tracker.recordTelemetry(true, 1000);
    tracker.recordTelemetry(false, 1050); // 50ms -> rounds to 1s
    expect(tracker.elapsedSeconds()).toBe(1);

    tracker.reset();
    tracker.recordTelemetry(true, 1000);
    // 60-second suspend gap should clamp to MAX_TUT_TICK_DELTA_MS (2000ms -> 2s)
    tracker.recordTelemetry(false, 61000);
    expect(tracker.elapsedSeconds()).toBe(MAX_TUT_TICK_DELTA_MS / 1000);
  });

  it('formats TUT cleanly and sums across sets', () => {
    expect(formatTut(null)).toBeNull();
    expect(formatTut(undefined)).toBeNull();
    expect(formatTut(0)).toBeNull();
    expect(formatTut(-5)).toBeNull();
    expect(formatTut(42)).toBe('42s');
    expect(formatTut(60)).toBe('1m');
    expect(formatTut(75)).toBe('1m 15s');

    expect(sumTutSeconds([])).toBeNull();
    expect(sumTutSeconds([{ timeUnderTensionSec: null }, { timeUnderTensionSec: 0 }])).toBeNull();
    expect(
      sumTutSeconds([
        { timeUnderTensionSec: 30 },
        { timeUnderTensionSec: null },
        { timeUnderTensionSec: 45 },
      ])
    ).toBe(75);
    expect(sumTutSeconds([{ timeUnderTensionSec: MAX_TUT_SECONDS + 500 }])).toBe(MAX_TUT_SECONDS);
  });
});

describe('SetLog timeUnderTensionSec schema upgrade', () => {
  let tempDir: string;
  let oldDb: PrismaClient;

  beforeAll(() => {
    const src = process.env.DATABASE_URL!.replace(/^file:/, '');
    tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-tut-upgrade-'));
    const copy = path.join(tempDir, 'old.db');
    fs.copyFileSync(src, copy);
    oldDb = new PrismaClient({ datasources: { db: { url: `file:${copy}` } } });
  });

  afterAll(async () => {
    await oldDb.$disconnect();
    fs.rmSync(tempDir, { recursive: true, force: true });
  });

  it('adds timeUnderTensionSec idempotently on an older database', async () => {
    await oldDb.$executeRawUnsafe('ALTER TABLE "SetLog" DROP COLUMN "timeUnderTensionSec"');
    const added = await ensureSetLogColumns(oldDb);
    expect(added).toContain('timeUnderTensionSec');
    const secondRun = await ensureSetLogColumns(oldDb);
    expect(secondRun).not.toContain('timeUnderTensionSec');
  });
});

describe('SetLog timeUnderTensionSec API & sync persistence', () => {
  let handle: SwonalServerHandle;
  let baseUrl: string;
  let exerciseId: string;
  const userId = DEFAULT_USERS.USER_ONE_ID;
  const sessionIds: string[] = [];

  beforeAll(async () => {
    handle = await createSwonalServer({ port: 0, daemonUrl: 'http://127.0.0.1:1' });
    baseUrl = `http://127.0.0.1:${handle.port}`;
    const ex = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
    exerciseId = ex.id;
  });

  afterAll(async () => {
    await handle.close();
    if (sessionIds.length > 0) {
      await prisma.setLog.deleteMany({ where: { sessionId: { in: sessionIds } } });
      await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds } } });
    }
  });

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

  async function postSet(sessionId: string, extra: Record<string, unknown> = {}) {
    return fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId,
        exerciseId,
        setNumber: 1,
        mode: 'standard',
        weightLb: 50,
        repsCompleted: 10,
        restSeconds: 0,
        ...extra,
      }),
    });
  }

  it('persists valid timeUnderTensionSec, defaults omitted to null, and rejects invalid values', async () => {
    const sid = await newSession();

    const withTut = await postSet(sid, { timeUnderTensionSec: 42 });
    expect(withTut.status).toBe(201);
    const bodyWithTut = (await withTut.json()) as { setLog: { id: string; timeUnderTensionSec: number | null } };
    expect(bodyWithTut.setLog.timeUnderTensionSec).toBe(42);

    const withoutTut = await postSet(sid, { setNumber: 2 });
    expect(withoutTut.status).toBe(201);
    const bodyWithoutTut = (await withoutTut.json()) as { setLog: { id: string; timeUnderTensionSec: number | null } };
    expect(bodyWithoutTut.setLog.timeUnderTensionSec).toBeNull();

    const negative = await postSet(sid, { setNumber: 3, timeUnderTensionSec: -1 });
    expect(negative.status).toBe(400);

    const tooLarge = await postSet(sid, { setNumber: 4, timeUnderTensionSec: 7201 });
    expect(tooLarge.status).toBe(400);

    const fractional = await postSet(sid, { setNumber: 5, timeUnderTensionSec: 12.5 });
    expect(fractional.status).toBe(400);
  });

  it('round-trips timeUnderTensionSec through sync push and pull', async () => {
    const sid = crypto.randomUUID();
    sessionIds.push(sid);
    const withTutId = crypto.randomUUID();
    const legacyId = crypto.randomUUID();
    const outOfRangeId = crypto.randomUUID();
    const stamp = Date.now();

    const pushRes = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-tut',
        sessions: [
          {
            id: sid,
            userId,
            templateId: null,
            startedAt: new Date(stamp - 300_000).toISOString(),
            completedAt: new Date(stamp).toISOString(),
            totalVolume: 0,
            updatedAtMs: stamp,
          },
        ],
        setLogs: [
          {
            id: withTutId,
            sessionId: sid,
            exerciseId,
            setNumber: 1,
            mode: 'standard',
            modifierPct: 0,
            weightLb: 50,
            repsCompleted: 10,
            volumeLb: 500,
            timeUnderTensionSec: 55,
            timestamp: new Date(stamp - 200_000).toISOString(),
            updatedAtMs: stamp,
            userId,
          },
          {
            id: legacyId,
            sessionId: sid,
            exerciseId,
            setNumber: 2,
            mode: 'standard',
            modifierPct: 0,
            weightLb: 50,
            repsCompleted: 10,
            volumeLb: 500,
            timestamp: new Date(stamp - 150_000).toISOString(),
            updatedAtMs: stamp,
            userId,
          },
          {
            id: outOfRangeId,
            sessionId: sid,
            exerciseId,
            setNumber: 3,
            mode: 'standard',
            modifierPct: 0,
            weightLb: 50,
            repsCompleted: 10,
            volumeLb: 500,
            timeUnderTensionSec: 99999,
            timestamp: new Date(stamp - 100_000).toISOString(),
            updatedAtMs: stamp,
            userId,
          },
        ],
      }),
    });
    expect(pushRes.status).toBe(200);

    const pullRes = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    expect(pullRes.status).toBe(200);
    const pull = (await pullRes.json()) as { setLogs: Array<{ id: string; timeUnderTensionSec: number | null }> };
    expect(pull.setLogs.find((l) => l.id === withTutId)?.timeUnderTensionSec).toBe(55);
    expect(pull.setLogs.find((l) => l.id === legacyId)?.timeUnderTensionSec).toBeNull();
    expect(pull.setLogs.find((l) => l.id === outOfRangeId)?.timeUnderTensionSec).toBeNull();
  });
});
