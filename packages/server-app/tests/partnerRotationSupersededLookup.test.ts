import { describe, expect, it, vi } from 'vitest';
import express from 'express';
import type { AddressInfo } from 'net';
import type { Server } from 'http';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { sessionCoordinator } from '../src/server/services/sessionState';

// Three Work-In logs rotate the lifter two, one, two while the first one's partner lookup is still pending. When
// it returns, its lifter and session are the active ones again, but a newer rotation has already sent its weight.
describe('Partner Work-In rotation whose lookup returns after newer rotations', () => {
  it("sends no weight over the newest rotation's, though its lifter is active again", async () => {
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
    // The first lookup of lifter two's best (the first log's rotation lookup: that log's own PR check is lifter
    // one's) waits until released, and then reports a best no other lookup gives: 200 lb, a 170 lb target.
    let delayArmed = false;
    let delayedStarted = false;
    let releaseDelayed: () => void = () => {};
    const delayed = new Promise<void>((resolve) => {
      releaseDelayed = resolve;
    });
    const spy = vi.spyOn(prisma.setLog, 'aggregate').mockImplementation(((
      args: Parameters<typeof prisma.setLog.aggregate>[0]
    ) => {
      if (delayArmed && JSON.stringify(args.where ?? {}).includes(DEFAULT_USERS.USER_TWO_ID)) {
        delayArmed = false;
        delayedStarted = true;
        return delayed.then(async () => {
          const real = await realAggregate(args);
          return { ...real, _max: { ...real._max, weightLb: 200 } };
        });
      }
      return realAggregate(args);
    }) as unknown as typeof prisma.setLog.aggregate);
    const logSet = (userId: string, setNumber: number) =>
      fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId,
          exerciseId: benchId,
          setNumber,
          mode: 'standard',
          weightLb: 55,
          repsCompleted: 10,
          restSeconds: 0,
        }),
      });
    let benchId = '';
    try {
      const bench = await prisma.exercise.findFirst({ where: { name: 'Bench Press' } });
      benchId = bench!.id;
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

      delayArmed = true;
      const first = logSet(DEFAULT_USERS.USER_ONE_ID, 1);
      const deadline = Date.now() + 5000;
      while (!delayedStarted) {
        if (Date.now() > deadline) throw new Error("timed out waiting for the first rotation's lookup");
        await new Promise((r) => setTimeout(r, 10));
      }
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect((await logSet(DEFAULT_USERS.USER_TWO_ID, 2)).status).toBe(201);
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_ONE_ID);
      expect((await logSet(DEFAULT_USERS.USER_ONE_ID, 3)).status).toBe(201);
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      const weightsBefore = sent.filter((m) => m.type === 'set_weight');
      expect(weightsBefore).toHaveLength(2);
      const newest = weightsBefore[1];
      expect(newest.weight_lb).not.toBe(170);

      releaseDelayed();
      const firstResp = await first;
      expect(firstResp.status).toBe(201);
      const body = (await firstResp.json()) as { partnerRotation: unknown; partnerRotationSuperseded: unknown };

      const weights = sent.filter((m) => m.type === 'set_weight');
      expect(weights).toEqual(weightsBefore);
      expect(weights[weights.length - 1]).toBe(newest);
      expect(body.partnerRotation).toBeNull();
      // Its rotation stands, so the logging client loads no next step over the newer rotation's weight.
      expect(body.partnerRotationSuperseded).toBe(true);
      expect(broadcasts.filter((m) => m.type === 'partner_rotated')).toHaveLength(2);
      expect(sent.filter((m) => m.type === 'reset_reps')).toHaveLength(3);
    } finally {
      releaseDelayed();
      spy.mockRestore();
      sessionCoordinator.setPartnerMode(false);
      if (sessionId) await prisma.workoutSession.delete({ where: { id: sessionId } }).catch(() => {});
      await new Promise<void>((resolve) => server.close(() => resolve()));
      await prisma.$disconnect();
    }
  });
});
