import { describe, expect, it, vi } from 'vitest';
import express from 'express';
import type { AddressInfo } from 'net';
import type { Server } from 'http';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { sessionCoordinator } from '../src/server/services/sessionState';

// A Work-In log rotates the lifter, and the daemon socket closes (and may come back) while the partner's weight
// lookup is still pending. The rotation began on the old link, so its weight must not go out on the new one: the
// daemon may have restarted, or anyone may have set a weight while the link was down. The rotation itself still
// stands and is announced, so the web client doesn't load the owner's next step on the partner's turn.
describe('Partner Work-In rotation whose lookup spans a daemon disconnect', () => {
  it('sends no weight and holds nothing, but still announces the rotation', async () => {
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
    // The rotation's lookup of lifter two's best (the log's own PR check is lifter one's) waits until released.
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
        return delayed.then(() => realAggregate(args));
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

      delayArmed = true;
      const logged = fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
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
      const deadline = Date.now() + 5000;
      while (!delayedStarted) {
        if (Date.now() > deadline) throw new Error("timed out waiting for the rotation's lookup");
        await new Promise((r) => setTimeout(r, 10));
      }
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      // What index.ts's daemon socket close handler does. sendToDaemon still succeeds afterwards: the link is back.
      rotationWeightHold.daemonDisconnected();
      releaseDelayed();

      const resp = await logged;
      expect(resp.status).toBe(201);
      const body = (await resp.json()) as {
        partnerRotation: { rotatedToUserId: string } | null;
        partnerRotationSuperseded: unknown;
      };
      expect(body.partnerRotation?.rotatedToUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect(body.partnerRotationSuperseded).toBe(false);
      expect(sent.filter((m) => m.type === 'set_weight')).toEqual([]);
      expect(sent.filter((m) => m.type === 'reset_reps')).toHaveLength(1);
      expect(broadcasts.filter((m) => m.type === 'partner_rotated')).toHaveLength(1);
      expect(rotationWeightHold.isHolding()).toBe(false);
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
