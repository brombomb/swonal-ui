import { describe, expect, it, vi } from 'vitest';
import express from 'express';
import type { AddressInfo } from 'net';
import type { Server } from 'http';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { sessionCoordinator } from '../src/server/services/sessionState';

describe("Partner Work-In rotation with a client's set_weight forwarded during the partner lookup", () => {
  it("sends and holds no rotation weight after the client's newer one, but still announces the rotation", async () => {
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
    // The partner's best is looked up after the rotation to lifter two; a client's set_weight is forwarded to the
    // daemon (index.ts tells the hold) before it returns.
    const spy = vi.spyOn(prisma.setLog, 'aggregate').mockImplementation(((
      args: Parameters<typeof prisma.setLog.aggregate>[0]
    ) => {
      if (JSON.stringify(args.where ?? {}).includes(DEFAULT_USERS.USER_TWO_ID)) {
        rotationWeightHold.otherSetWeightSent();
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
      expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect(sent.filter((m) => m.type === 'set_weight')).toEqual([]);
      expect(sent.some((m) => m.type === 'reset_reps')).toBe(true);
      // The rotation stands and lifter two is still its lifter: announced (clients only refresh on it), while the
      // response's partnerRotation stays null, since its weight never went out.
      expect(broadcasts.filter((m) => m.type === 'partner_rotated')).toEqual([
        expect.objectContaining({ type: 'partner_rotated', userId: DEFAULT_USERS.USER_TWO_ID, exerciseId: bench!.id }),
      ]);
      expect(body.partnerRotation).toBeNull();
      // So the logging client loads no next step over the client's weight.
      expect(body.partnerRotationSuperseded).toBe(true);
      // A refusal of the client's set_weight is not taken for the rotation's, so nothing is resent over it.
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
