import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import express from 'express';
import type { AddressInfo } from 'net';
import type { Server } from 'http';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { sessionCoordinator } from '../src/server/services/sessionState';

// A Work-In set logged through the server: the partner's weight is the server's own load, so it goes out
// flagged require_disengaged (the daemon refuses it mid-lift), and set_logged names who lifted.
describe('Partner Work-In rotation', () => {
  const sent: Array<Record<string, unknown>> = [];
  const broadcasts: Array<Record<string, unknown>> = [];
  let server: Server;
  let baseUrl: string;
  const createdSessions: string[] = [];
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

  /** The owner's session; [lifterId] logs a set into it with Work-In on. */
  async function logSet(lifterId: string) {
    const sessResp = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
    });
    expect(sessResp.status).toBe(201);
    const session = (await sessResp.json()) as { id: string };
    createdSessions.push(session.id);
    sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);
    sent.length = 0;
    broadcasts.length = 0;
    const setResp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId: lifterId,
        exerciseId: benchId,
        setNumber: 1,
        mode: 'standard',
        weightLb: 55,
        repsCompleted: 10,
        restSeconds: 0,
      }),
    });
    expect(setResp.status).toBe(201);
    return session.id;
  }

  it('sends the partner weight flagged require_disengaged', async () => {
    await logSet(DEFAULT_USERS.USER_ONE_ID);
    const weights = sent.filter((m) => m.type === 'set_weight');
    expect(weights).toHaveLength(1);
    expect(weights[0].require_disengaged).toBe(true);
    expect(broadcasts.some((m) => m.type === 'partner_rotated')).toBe(true);
  });

  it('names who lifted in the set_logged broadcast, not only the session owner', async () => {
    const sessionId = await logSet(DEFAULT_USERS.USER_TWO_ID);
    const logged = broadcasts.filter((m) => m.type === 'set_logged');
    expect(logged).toHaveLength(1);
    const setLog = logged[0].setLog as { userId?: string; sessionId?: string; exerciseId?: string };
    expect(setLog.userId).toBe(DEFAULT_USERS.USER_TWO_ID);
    expect(setLog.sessionId).toBe(sessionId);
    expect(setLog.exerciseId).toBe(benchId);
  });
});

describe('Partner Work-In rotation weight refused by the daemon', () => {
  it('is held and resent on the first daemon frame reading the weight off', async () => {
    const { rotationWeightHold } = await import('../src/server/services/rotationWeight');
    const sent: Array<Record<string, unknown>> = [];
    const app = express();
    app.use(express.json());
    app.use(
      '/api',
      createApiRouter({
        sendToDaemon: (msg) => {
          sent.push(msg);
          return true;
        },
        broadcastToClients: () => {},
        isDaemonConnected: () => true,
      })
    );
    const server = await new Promise<Server>((resolve) => {
      const s = app.listen(0, '127.0.0.1', () => resolve(s));
    });
    const baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    let sessionId = '';
    try {
      const bench = await prisma.exercise.findFirst({ where: { name: 'Bench Press' } });
      const sessResp = await fetch(`${baseUrl}/api/sessions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
      });
      sessionId = ((await sessResp.json()) as { id: string }).id;
      sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);
      const setResp = await fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId: DEFAULT_USERS.USER_ONE_ID,
          exerciseId: bench!.id,
          setNumber: 1,
          mode: 'standard',
          weightLb: 55,
          repsCompleted: 10,
          restSeconds: 0,
        }),
      });
      expect(setResp.status).toBe(201);
      const rotation = sent.find((m) => m.type === 'set_weight');
      expect(rotation?.require_disengaged).toBe(true);
      sent.length = 0;
      expect(
        rotationWeightHold.onDaemonError(
          { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' },
          Date.now()
        )
      ).toBe(true);
      const send = (msg: Record<string, unknown>) => {
        sent.push(msg);
        return true;
      };
      rotationWeightHold.onDaemonTelemetry({ weight_enabled: true, link_lost: false }, Date.now(), send);
      expect(sent).toEqual([]);
      rotationWeightHold.onDaemonTelemetry({ weight_enabled: false, link_lost: false }, Date.now(), send);
      expect(sent).toEqual([rotation]);
    } finally {
      sessionCoordinator.setPartnerMode(false);
      if (sessionId) await prisma.workoutSession.delete({ where: { id: sessionId } }).catch(() => {});
      await new Promise<void>((resolve) => server.close(() => resolve()));
      // So the file's temp database can be removed.
      await prisma.$disconnect();
    }
  });
});

describe('Partner Work-In rotation weight that could not be sent', () => {
  it("drops an older rotation's held weight, so it is never resent under a later rotation", async () => {
    const { rotationWeightHold } = await import('../src/server/services/rotationWeight');
    const sent: Array<Record<string, unknown>> = [];
    let daemonUp = true;
    const app = express();
    app.use(express.json());
    app.use(
      '/api',
      createApiRouter({
        sendToDaemon: (msg) => {
          if (!daemonUp) return false;
          sent.push(msg);
          return true;
        },
        broadcastToClients: () => {},
        isDaemonConnected: () => daemonUp,
      })
    );
    const server = await new Promise<Server>((resolve) => {
      const s = app.listen(0, '127.0.0.1', () => resolve(s));
    });
    const baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    let sessionId = '';
    try {
      const bench = await prisma.exercise.findFirst({ where: { name: 'Bench Press' } });
      const sessResp = await fetch(`${baseUrl}/api/sessions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
      });
      sessionId = ((await sessResp.json()) as { id: string }).id;
      sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);
      const logSet = async (userId: string, setNumber: number) => {
        const resp = await fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            userId,
            exerciseId: bench!.id,
            setNumber,
            mode: 'standard',
            weightLb: 55,
            repsCompleted: 10,
            restSeconds: 0,
          }),
        });
        expect(resp.status).toBe(201);
      };
      // To lifter two: sent, and refused (the weight was on).
      await logSet(DEFAULT_USERS.USER_ONE_ID, 1);
      expect(sent.some((m) => m.type === 'set_weight')).toBe(true);
      expect(
        rotationWeightHold.onDaemonError(
          { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' },
          Date.now()
        )
      ).toBe(true);
      // Back to lifter one, then to lifter two again, with the daemon unreachable for both.
      daemonUp = false;
      await logSet(DEFAULT_USERS.USER_TWO_ID, 1);
      await logSet(DEFAULT_USERS.USER_ONE_ID, 2);
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect(rotationWeightHold.isHolding()).toBe(false);
      daemonUp = true;
      sent.length = 0;
      rotationWeightHold.onDaemonTelemetry({ weight_enabled: false, link_lost: false }, Date.now(), (msg) => {
        sent.push(msg);
        return true;
      });
      expect(sent).toEqual([]);
    } finally {
      sessionCoordinator.setPartnerMode(false);
      if (sessionId) await prisma.workoutSession.delete({ where: { id: sessionId } }).catch(() => {});
      await new Promise<void>((resolve) => server.close(() => resolve()));
      await prisma.$disconnect();
    }
  });
});

describe('Partner Work-In rotation whose lifter changes during the partner lookup', () => {
  it("sends and holds no weight for the lifter it rotated to once another one is active", async () => {
    const { rotationWeightHold } = await import('../src/server/services/rotationWeight');
    const sent: Array<Record<string, unknown>> = [];
    const broadcasts: Array<Record<string, unknown>> = [];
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
    const server = await new Promise<Server>((resolve) => {
      const s = app.listen(0, '127.0.0.1', () => resolve(s));
    });
    const baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    let sessionId = '';
    // The partner's best comes from their live sets (workingMaxWeightLb), so the lookup is the set aggregate for them.
    const realAggregate = prisma.setLog.aggregate.bind(prisma.setLog);
    // The partner's best is looked up after the rotation to lifter two; lifter one is picked again (another
    // client's set_active_user) before it returns.
    const spy = vi.spyOn(prisma.setLog, 'aggregate').mockImplementation(((
      args: Parameters<typeof prisma.setLog.aggregate>[0]
    ) => {
      if (JSON.stringify(args.where ?? {}).includes(DEFAULT_USERS.USER_TWO_ID)) {
        sessionCoordinator.setActiveUser(DEFAULT_USERS.USER_ONE_ID);
      }
      return realAggregate(args);
    }) as unknown as typeof prisma.setLog.aggregate);
    try {
      const bench = await prisma.exercise.findFirst({ where: { name: 'Bench Press' } });
      const sessResp = await fetch(`${baseUrl}/api/sessions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
      });
      sessionId = ((await sessResp.json()) as { id: string }).id;
      sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);
      rotationWeightHold.unsentRotation();
      sent.length = 0;
      broadcasts.length = 0;
      const setResp = await fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId: DEFAULT_USERS.USER_ONE_ID,
          exerciseId: bench!.id,
          setNumber: 1,
          mode: 'standard',
          weightLb: 55,
          repsCompleted: 10,
          restSeconds: 0,
        }),
      });
      expect(setResp.status).toBe(201);
      const body = (await setResp.json()) as { partnerRotation: unknown; partnerRotationSuperseded: unknown };
      expect(spy).toHaveBeenCalledWith(
        expect.objectContaining({
          where: expect.objectContaining({
            exerciseId: bench!.id,
            OR: expect.arrayContaining([{ userId: DEFAULT_USERS.USER_TWO_ID }]),
          }),
        })
      );
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_ONE_ID);
      expect(sent.filter((m) => m.type === 'set_weight')).toEqual([]);
      expect(sent.some((m) => m.type === 'reset_reps')).toBe(true);
      expect(broadcasts.some((m) => m.type === 'partner_rotated')).toBe(false);
      expect(body.partnerRotation).toBeNull();
      // The rotation to lifter two was still made: the logging client loads no next step over lifter one's pick.
      expect(body.partnerRotationSuperseded).toBe(true);
      // A refusal of some other set_weight is not taken for lifter two's weight, so nothing is resent for them.
      expect(
        rotationWeightHold.onDaemonError(
          { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' },
          Date.now()
        )
      ).toBe(false);
      expect(rotationWeightHold.isHolding()).toBe(false);
    } finally {
      spy.mockRestore();
      sessionCoordinator.setPartnerMode(false);
      if (sessionId) await prisma.workoutSession.delete({ where: { id: sessionId } }).catch(() => {});
      await new Promise<void>((resolve) => server.close(() => resolve()));
      await prisma.$disconnect();
    }
  });
});
