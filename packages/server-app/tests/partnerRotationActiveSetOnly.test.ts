import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import express from 'express';
import type { AddressInfo } from 'net';
import type { Server } from 'http';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { sessionCoordinator } from '../src/server/services/sessionState';

// A Work-In rotation (shared active lifter, flagged rotation weight, partner_rotated) follows only the active
// lifter's set in the active session.
describe('Partner Work-In rotation only for the active set', () => {
  const sent: Array<Record<string, unknown>> = [];
  const broadcasts: Array<Record<string, unknown>> = [];
  const createdSessions: string[] = [];
  let server: Server;
  let baseUrl = '';
  let benchId = '';

  beforeAll(async () => {
    const app = express();
    app.use(express.json());
    app.use(
      '/api',
      createApiRouter({
        sendToDaemon: (msg) => {
          sent.push(msg);
          return true;
        },
        broadcastToClients: (msg) => {
          broadcasts.push(msg as Record<string, unknown>);
        },
        isDaemonConnected: () => true,
      })
    );
    server = await new Promise<Server>((resolve) => {
      const s = app.listen(0, '127.0.0.1', () => resolve(s));
    });
    baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    const bench = await prisma.exercise.findFirst({ where: { name: 'Bench Press' } });
    benchId = bench!.id;
  });

  afterAll(async () => {
    sessionCoordinator.setPartnerMode(false);
    for (const id of createdSessions) {
      await prisma.workoutSession.delete({ where: { id } }).catch(() => {});
    }
    await new Promise<void>((resolve) => server.close(() => resolve()));
    await prisma.$disconnect();
  });

  beforeEach(() => {
    sessionCoordinator.setPartnerMode(false);
  });

  /** Starts a session for lifter one; it becomes the active session. */
  async function startSession(): Promise<string> {
    const resp = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
    });
    expect(resp.status).toBe(201);
    const id = ((await resp.json()) as { id: string }).id;
    createdSessions.push(id);
    return id;
  }

  async function logSet(sessionId: string, userId: string, extra: { side?: number; nextStep?: Record<string, unknown> } = {}) {
    const resp = await fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId,
        exerciseId: benchId,
        setNumber: 1,
        mode: 'standard',
        weightLb: 55,
        repsCompleted: 10,
        restSeconds: 0,
        ...extra,
      }),
    });
    expect(resp.status).toBe(201);
    const body = (await resp.json()) as {
      partnerRotation: unknown;
      partnerRotationSuperseded: unknown;
      partnerTurnHeld: unknown;
    };
    // None of these sets has a rotation overtaken during its lookup.
    expect(body.partnerRotationSuperseded).toBe(false);
    return body;
  }

  function startWorkIn() {
    // Lifter one is the active one.
    sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);
    sent.length = 0;
    broadcasts.length = 0;
  }

  function expectNoRotation(body: { partnerRotation: unknown; partnerTurnHeld: unknown }) {
    expect(body.partnerRotation).toBeNull();
    // Work-In is on, so the logging client must not load its next step over the partner's turn.
    expect(body.partnerTurnHeld).toBe(true);
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_ONE_ID);
    expect(sent.filter((m) => m.type === 'set_weight')).toEqual([]);
    expect(sent.some((m) => m.type === 'reset_reps')).toBe(true);
    expect(broadcasts.some((m) => m.type === 'partner_rotated')).toBe(false);
    expect(broadcasts.some((m) => m.type === 'set_logged')).toBe(true);
  }

  it.each([[15, 65], [undefined, 5]] as const)(
    'sizes an imported Work In step for the incoming partner with rep goal %s',
    async (targetReps, expected) => {
      const partner = await prisma.user.create({ data: { name: 'Program partner' } });
      try {
        await prisma.personalRecord.create({
          data: { userId: partner.id, exerciseId: benchId, maxWeightLb: 100, oneRepMaxEst: 110 },
        });
        const sessionId = await startSession();
        sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, partner.id]);
        sent.length = 0;
        await logSet(sessionId, DEFAULT_USERS.USER_ONE_ID, {
          nextStep: {
            exerciseId: benchId, mode: 'standard', modifierPct: 0, targetWeightLb: 5,
            autoWeight: true, targetReps, programLoadPct: 100,
          },
        });
        expect(sent.filter((m) => m.type === 'set_weight')).toEqual([
          expect.objectContaining({ weight_lb: expected, require_disengaged: true }),
        ]);
      } finally {
        sessionCoordinator.setPartnerMode(false);
        await prisma.user.delete({ where: { id: partner.id } });
      }
    },
  );

  it('does not rotate for a set logged to a session that is not the active one', async () => {
    const older = await startSession();
    const active = await startSession();
    expect(sessionCoordinator.getState().activeSessionId).toBe(active);
    startWorkIn();
    expectNoRotation(await logSet(older, DEFAULT_USERS.USER_ONE_ID));
  });

  it("does not rotate for a set logged by a lifter who isn't the active one", async () => {
    const active = await startSession();
    startWorkIn();
    expectNoRotation(await logSet(active, DEFAULT_USERS.USER_TWO_ID));
  });

  it("rotates for the active lifter's set in the active session", async () => {
    const active = await startSession();
    startWorkIn();
    const body = await logSet(active, DEFAULT_USERS.USER_ONE_ID);
    expect(body.partnerRotation).toMatchObject({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID });
    expect(body.partnerTurnHeld).toBe(false);
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
    expect(sent.filter((m) => m.type === 'set_weight')).toHaveLength(1);
    expect(broadcasts.some((m) => m.type === 'partner_rotated')).toBe(true);
  });

  it('resets reps on deletion before the fallback lifter takes over', async () => {
    const outgoing = await prisma.user.create({ data: { name: 'Outgoing lifter' } });
    sessionCoordinator.setPartnerMode(true, [outgoing.id, DEFAULT_USERS.USER_TWO_ID]);
    const before = sessionCoordinator.getState();
    sent.length = 0;
    const response = await fetch(`${baseUrl}/api/users/${outgoing.id}`, { method: 'DELETE' });
    expect(response.status).toBe(200);
    expect(sent.filter(msg => msg.type === 'reset_reps')).toHaveLength(1);
    expect(sessionCoordinator.getState().activeUserId).not.toBe(outgoing.id);
    expect(sessionCoordinator.workInHandoffSince(before).resetReps).toBe(false);
  });

  it("holds the logging client's next step for a second log of a set that already rotated", async () => {
    // Two web clients both auto-log lifter one's set on the same weight-off frame: the first rotates.
    const active = await startSession();
    startWorkIn();
    const first = await logSet(active, DEFAULT_USERS.USER_ONE_ID);
    expect(first.partnerRotation).toMatchObject({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID });
    const rotationWeights = sent.filter((m) => m.type === 'set_weight');
    expect(rotationWeights).toHaveLength(1);

    const second = await logSet(active, DEFAULT_USERS.USER_ONE_ID);
    expect(second.partnerRotation).toBeNull();
    expect(second.partnerTurnHeld).toBe(true);
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
    expect(sent.filter((m) => m.type === 'set_weight')).toEqual(rotationWeights);
  });

  it("keeps the active lifter's turn after Side 1 of a one-side set, and rotates after Side 2", async () => {
    const active = await startSession();
    startWorkIn();
    const side1 = await logSet(active, DEFAULT_USERS.USER_ONE_ID, { side: 1 });
    expect(side1.partnerRotation).toBeNull();
    // Their own turn: the logging client goes on to their Side 2.
    expect(side1.partnerTurnHeld).toBe(false);
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_ONE_ID);
    expect(sent.filter((m) => m.type === 'set_weight')).toEqual([]);
    expect(sent.some((m) => m.type === 'reset_reps')).toBe(true);
    expect(broadcasts.some((m) => m.type === 'partner_rotated')).toBe(false);

    const side2 = await logSet(active, DEFAULT_USERS.USER_ONE_ID, { side: 2 });
    expect(side2.partnerRotation).toMatchObject({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID });
    expect(side2.partnerTurnHeld).toBe(false);
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);

    // The partner does both sides too, then it is lifter one's turn again.
    expect((await logSet(active, DEFAULT_USERS.USER_TWO_ID, { side: 1 })).partnerRotation).toBeNull();
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
    expect((await logSet(active, DEFAULT_USERS.USER_TWO_ID, { side: 2 })).partnerRotation).toMatchObject({
      rotatedToUserId: DEFAULT_USERS.USER_ONE_ID,
    });
  });

  it("still holds the logging client's next step for another lifter's Side 1", async () => {
    const active = await startSession();
    startWorkIn();
    expectNoRotation(await logSet(active, DEFAULT_USERS.USER_TWO_ID, { side: 1 }));
  });

  it('lets the logging client load its next step when Work-In is off', async () => {
    const active = await startSession();
    sent.length = 0;
    const body = await logSet(active, DEFAULT_USERS.USER_ONE_ID);
    expect(body.partnerRotation).toBeNull();
    expect(body.partnerTurnHeld).toBe(false);
  });
});
