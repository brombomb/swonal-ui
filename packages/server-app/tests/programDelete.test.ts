import express from 'express';
import { randomUUID } from 'node:crypto';
import type { Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { afterAll, beforeAll, beforeEach, expect, it, vi } from 'vitest';
import { ZodError } from 'zod';
import { prisma } from '../src/server/db';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { changeProgram, createProgram, listPrograms } from '../src/server/services/programs';

let server: Server;
const broadcast = vi.fn();
beforeAll(async () => {
  const app = express();
  app.use(express.json());
  app.use('/api', createApiRouter({
    sendToDaemon: () => true, broadcastToClients: broadcast, isDaemonConnected: () => true,
  }));
  app.use(((err, _req, res, _next) => {
    res.status(err instanceof ZodError ? 400 : 500).json({ error: String(err) });
  }) as express.ErrorRequestHandler);
  server = await new Promise<Server>(resolve => {
    const s = app.listen(0, '127.0.0.1', () => resolve(s));
  });
});
afterAll(async () => {
  await new Promise<void>(resolve => server.close(() => resolve()));
  await prisma.$disconnect();
});
beforeEach(() => broadcast.mockClear());

async function remove(id: string, query: string) {
  const { port } = server.address() as AddressInfo;
  const response = await fetch(`http://127.0.0.1:${port}/api/programs/${id}${query}`, { method: 'DELETE' });
  return { status: response.status, body: await response.json() };
}

async function lifterWithRoutine(name: string) {
  const { id: userId } = await prisma.user.create({ data: { name } });
  const { id: templateId } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  return { userId, templateId };
}

it('deletes a program, records the mark for the trainer and keeps workouts, routines and other runs', async () => {
  const { userId, templateId } = await lifterWithRoutine('Program remover');
  const older = await createProgram({ userId, name: 'Older', weeks: [[templateId]] });
  const active = await createProgram({ userId, name: 'Active', weeks: [[templateId]] });
  const session = await prisma.workoutSession.create({ data: { userId, templateId, completedAt: new Date() } });

  expect(await remove(active.id, `?userId=${userId}&revision=${active.run.revision}`))
    .toEqual({ status: 200, body: { deleted: true } });
  expect(broadcast).toHaveBeenCalledWith({ type: 'templates_updated' });
  const left = await listPrograms(userId);
  expect(left.map(p => [p.id, p.run.status])).toEqual([[older.id, 'paused']]);
  expect(await prisma.programDeletion.findUnique({ where: { id_userId: { id: active.id, userId } } })).not.toBeNull();
  expect(await prisma.workoutTemplate.findUnique({ where: { id: templateId } })).toMatchObject({ deletedAt: null });
  expect(await prisma.workoutSession.findUnique({ where: { id: session.id } })).not.toBeNull();

  // Repeating it is fine.
  expect((await remove(active.id, `?userId=${userId}`)).status).toBe(200);
});

it('refuses a stale or malformed revision, a missing lifter and a program the lifter never had', async () => {
  const { userId, templateId } = await lifterWithRoutine('Careful remover');
  const { userId: otherId } = await lifterWithRoutine('Someone else');
  const plan = await createProgram({ userId, name: 'Kept', weeks: [[templateId]] });
  await changeProgram({ userId, programId: plan.id, action: 'favorite' });

  for (const revision of [String(plan.run.revision), 'x', '', '%20', '-1']) {
    expect((await remove(plan.id, `?userId=${userId}&revision=${revision}`)).status, `revision=${revision}`).toBe(400);
  }
  expect((await remove(plan.id, '')).status, 'no lifter named').toBe(400);
  expect((await remove(plan.id, `?userId=${userId}&revision[toString]=x`)).status, 'a revision object').toBe(400);
  expect((await remove(plan.id, '?userId=nobody')).status, 'unknown lifter').toBe(400);
  expect((await remove('not-an-id', `?userId=${userId}`)).status).toBe(400);
  expect((await remove(randomUUID(), `?userId=${userId}`)).status).toBe(404);
  // Refused as malformed, not looked up.
  expect((await remove(randomUUID(), `?userId=${userId}&revision=${'9'.repeat(30)}`)).status).toBe(400);
  expect((await remove(plan.id, `?userId=${otherId}`)).status, 'another lifter').toBe(404);
  expect(broadcast).not.toHaveBeenCalled();
  expect((await listPrograms(userId)).map(p => p.id)).toEqual([plan.id]);
  expect(await prisma.programDeletion.count({ where: { userId: { in: [userId, otherId] } } })).toBe(0);
});

it('refuses a removed lifter, also for a program that was already deleted', async () => {
  const { userId, templateId } = await lifterWithRoutine('Removed lifter');
  const kept = await createProgram({ userId, name: 'Kept', weeks: [[templateId]] });
  const gone = await createProgram({ userId, name: 'Gone', weeks: [[templateId]] });
  expect((await remove(gone.id, `?userId=${userId}`)).status).toBe(200);
  await prisma.user.update({ where: { id: userId }, data: { deletedAt: new Date() } });
  for (const { id } of [kept, gone]) expect((await remove(id, `?userId=${userId}`)).status).toBe(400);
  expect(await prisma.trainingProgram.findUnique({ where: { id: kept.id } })).not.toBeNull();
});
