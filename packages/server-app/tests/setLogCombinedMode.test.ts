import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { COMPOSITE_MODES } from '../src/server/modeCombos';

describe('Logging a set in a combined mode', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let exerciseId: string;
  let sessionId: string;
  const userId = DEFAULT_USERS.USER_ONE_ID;

  function logSet(mode: string, setNumber: number): Promise<Response> {
    return fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, exerciseId, setNumber, mode, modifierPct: 25, weightLb: 40, repsCompleted: 8, restSeconds: 0 }),
    });
  }

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    exerciseId = (await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } })).id;
    const res = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId }),
    });
    expect(res.status).toBe(201);
    sessionId = ((await res.json()) as { id: string }).id;
  });

  afterAll(async () => {
    await prisma.personalRecord.deleteMany({ where: { userId, exerciseId } });
    await prisma.setLog.deleteMany({ where: { sessionId } });
    await prisma.workoutSession.deleteMany({ where: { id: sessionId } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('saves each of the six combined modes as sent', async () => {
    for (const [i, mode] of COMPOSITE_MODES.entries()) {
      const res = await logSet(mode, i + 1);
      expect(res.status, mode).toBe(201);
    }
    const saved = await prisma.setLog.findMany({ where: { sessionId }, orderBy: { setNumber: 'asc' } });
    expect(saved.map((s) => s.mode)).toEqual([...COMPOSITE_MODES]);
  });

  it('refuses other combinations and spellings without saving', async () => {
    const before = await prisma.setLog.count({ where: { sessionId } });
    for (const mode of ['standard+burnout', 'spotter+burnout', 'bell_eccentric+spotter', 'CHAINS+BURNOUT']) {
      const res = await logSet(mode, 99);
      expect(res.status, mode).toBe(400);
    }
    expect(await prisma.setLog.count({ where: { sessionId } })).toBe(before);
  });
});
