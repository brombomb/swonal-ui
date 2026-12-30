import { PrismaClient } from '@prisma/client';
import { randomUUID } from 'crypto';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { createCustomWorkoutTemplate, getUserWorkouts, queueWorkoutForSession } from '../src/server/mcp/mcpServer';
import { sweepOrphanedLifterRows } from '../src/server/services/lifterRows';

// Removing a lifter takes their saved routines and friends along: the web delete, a deletion pushed by
// a kiosk, rows older versions left live (swept at start), and every routine list in the meantime.
describe('a removed lifter takes their routines and friends along', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let seq = 0;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await srv.close();
    await prisma.$disconnect();
  });

  /** A live lifter with one live routine and one live friend; [deleted] stamps only the user row. */
  async function lifterWithRows(label: string, deleted = false) {
    seq += 1;
    const userId = `lifter-${label}-${seq}-${Date.now()}`;
    await prisma.user.create({
      data: { id: userId, name: `Lifter ${label}`, deletedAt: deleted ? new Date(Date.now() - 86_400_000) : null },
    });
    const templateId = `tpl-${userId}`;
    await prisma.workoutTemplate.create({
      data: { id: templateId, userId, name: `Routine of ${label}`, blocksJson: '[]' },
    });
    const friend = await prisma.friend.create({
      data: { userId, npub: `npub-${userId}`, pubkeyHex: `hex-${userId}`, displayName: 'Pal' },
    });
    return { userId, templateId, friendId: friend.id };
  }

  async function stateTemplateIds(): Promise<string[]> {
    const state = (await (await fetch(`${baseUrl}/api/state`)).json()) as { templates: Array<{ id: string }> };
    return state.templates.map((t) => t.id);
  }

  async function listedTemplateIds(query = ''): Promise<string[]> {
    const list = (await (await fetch(`${baseUrl}/api/templates${query}`)).json()) as Array<{ id: string }>;
    return list.map((t) => t.id);
  }

  async function pullSince(sinceMs: number) {
    const res = await fetch(`${baseUrl}/api/sync/pull?since=${sinceMs}`);
    expect(res.status).toBe(200);
    return (await res.json()) as {
      templates: Array<{ id: string; deletedAtMs: number | null }>;
      friends: Array<{ id: string; deletedAtMs: number | null }>;
    };
  }

  it('a pushed lifter deletion flags their routines and friends, and pull returns them deleted', async () => {
    const kept = await lifterWithRows('kept');
    const gone = await lifterWithRows('pushed');
    const beforeMs = Date.now() - 1000;

    const pushedAtMs = Date.now() + 1;
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-1',
        pushedAtMs,
        users: [{ id: gone.userId, name: 'Lifter pushed', updatedAtMs: pushedAtMs, deletedAtMs: pushedAtMs }],
        // A kiosk without the cascade sends the routine live in the same push (and it wins on its stamp).
        templates: [{ id: gone.templateId, userId: gone.userId, name: 'Routine of pushed', blocksJson: '[]', updatedAtMs: pushedAtMs }],
      }),
    });
    expect(res.status).toBe(200);

    const tpl = await prisma.workoutTemplate.findUnique({ where: { id: gone.templateId } });
    expect(tpl?.deletedAt).not.toBeNull();
    const friend = await prisma.friend.findUnique({ where: { id: gone.friendId } });
    expect(friend?.deletedAt).not.toBeNull();
    expect((await prisma.workoutTemplate.findUnique({ where: { id: kept.templateId } }))?.deletedAt).toBeNull();
    expect((await prisma.friend.findUnique({ where: { id: kept.friendId } }))?.deletedAt).toBeNull();

    const pull = await pullSince(beforeMs);
    expect(pull.templates.find((t) => t.id === gone.templateId)?.deletedAtMs).toEqual(expect.any(Number));
    expect(pull.friends.find((f) => f.id === gone.friendId)?.deletedAtMs).toEqual(expect.any(Number));
    expect(await stateTemplateIds()).toContain(kept.templateId);
    expect(await stateTemplateIds()).not.toContain(gone.templateId);
  });

  it('a push that restores a lifter keeps their routines and friends, even with older routine rows in it', async () => {
    // The server holds the lifter deleted and their rows still live (not swept yet).
    const back = await lifterWithRows('restored', true);
    const deletedAt = (await prisma.user.findUnique({ where: { id: back.userId } }))!.updatedAt.getTime();

    const restoredAtMs = Date.now() + 1;
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-1',
        pushedAtMs: restoredAtMs,
        users: [{ id: back.userId, name: 'Lifter restored', updatedAtMs: restoredAtMs, deletedAtMs: null }],
        // Older than the server's copy: not applied, and must not be swept either.
        templates: [{ id: back.templateId, userId: back.userId, name: 'Routine of restored', blocksJson: '[]', updatedAtMs: deletedAt - 60_000 }],
      }),
    });
    expect(res.status).toBe(200);

    expect((await prisma.user.findUnique({ where: { id: back.userId } }))?.deletedAt).toBeNull();
    expect((await prisma.workoutTemplate.findUnique({ where: { id: back.templateId } }))?.deletedAt).toBeNull();
    expect((await prisma.friend.findUnique({ where: { id: back.friendId } }))?.deletedAt).toBeNull();
    expect(await stateTemplateIds()).toContain(back.templateId);
  });

  it('MCP routine creation and queueing (MCP and REST) refuse a deleted lifter', async () => {
    const live = await lifterWithRows('queue-live');
    const gone = await lifterWithRows('queue-gone', true);
    const exercise = await prisma.exercise.findFirst({ where: { deletedAt: null } });
    const blocks = [
      { blockType: 'STRAIGHT_SET' as const, restSeconds: 60, items: [{ exerciseId: exercise!.id, sets: 1, targetReps: 10, mode: 'standard' as const, modifierPct: 0, targetWeightLb: 20 }] },
    ];

    await expect(createCustomWorkoutTemplate({ userId: gone.userId, name: 'For nobody', blocks })).rejects.toThrow(/User not found/);
    expect(await prisma.workoutTemplate.count({ where: { userId: gone.userId, name: 'For nobody' } })).toBe(0);

    await expect(queueWorkoutForSession({ userId: gone.userId, templateId: live.templateId })).rejects.toThrow(/User not found/);
    const viaRest = await fetch(`${baseUrl}/api/templates/${live.templateId}/queue`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: gone.userId }),
    });
    expect(viaRest.status).toBe(404);
    expect(await prisma.appSetting.findUnique({ where: { key: 'pending_queued_workout' } })).toBeNull();

    // A live lifter still queues.
    const ok = await fetch(`${baseUrl}/api/templates/${live.templateId}/queue`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: live.userId }),
    });
    expect(ok.status).toBe(200);
    await prisma.appSetting.deleteMany({ where: { key: 'pending_queued_workout' } });
  });

  it('/state, /templates and the MCP workouts listing skip routines of a deleted lifter before any sweep', async () => {
    const kept = await lifterWithRows('listed');
    const orphan = await lifterWithRows('orphan', true);

    const state = await stateTemplateIds();
    expect(state).toContain(kept.templateId);
    expect(state).not.toContain(orphan.templateId);
    const listed = await listedTemplateIds();
    expect(listed).toContain(kept.templateId);
    expect(listed).not.toContain(orphan.templateId);
    expect(await listedTemplateIds(`?userId=${orphan.userId}`)).toEqual([]);
    expect((await getUserWorkouts(orphan.userId)).templates).toEqual([]);
    expect((await getUserWorkouts(kept.userId)).templates.map((t) => t.id)).toEqual([kept.templateId]);

    // Hidden, not changed: the row is still live until a sweep flags it.
    expect((await prisma.workoutTemplate.findUnique({ where: { id: orphan.templateId } }))?.deletedAt).toBeNull();
  });

  it('server start sweeps rows a deleted lifter left live, once (idempotent)', async () => {
    const kept = await lifterWithRows('start-kept');
    const orphan = await lifterWithRows('start-orphan', true);
    const created = await prisma.workoutTemplate.findUnique({ where: { id: orphan.templateId } });
    await new Promise((r) => setTimeout(r, 20));
    // A kiosk that synced after the rows were written must still get the deletions.
    const cursorMs = Date.now();

    const restarted = await createSwonalServer({ port: 0, connectDaemonWs: false });
    await restarted.close();

    const tpl = await prisma.workoutTemplate.findUnique({ where: { id: orphan.templateId } });
    const friend = await prisma.friend.findUnique({ where: { id: orphan.friendId } });
    expect(tpl?.deletedAt).not.toBeNull();
    expect(friend?.deletedAt).not.toBeNull();
    expect((await prisma.workoutTemplate.findUnique({ where: { id: kept.templateId } }))?.deletedAt).toBeNull();
    expect(tpl!.updatedAt.getTime()).toBeGreaterThan(created!.updatedAt.getTime());
    const pull = await pullSince(cursorMs);
    expect(pull.templates.find((t) => t.id === orphan.templateId)?.deletedAtMs).toEqual(expect.any(Number));
    expect(pull.friends.find((f) => f.id === orphan.friendId)?.deletedAtMs).toEqual(expect.any(Number));
    expect(pull.templates.some((t) => t.id === kept.templateId)).toBe(false);

    // Again: nothing left to flag, and the flagged rows keep their stamps.
    expect(await sweepOrphanedLifterRows(prisma)).toEqual({ templates: 0, friends: 0 });
    const again = await createSwonalServer({ port: 0, connectDaemonWs: false });
    await again.close();
    const tplAfter = await prisma.workoutTemplate.findUnique({ where: { id: orphan.templateId } });
    expect(tplAfter?.updatedAt.getTime()).toBe(tpl?.updatedAt.getTime());
    expect(tplAfter?.deletedAt?.getTime()).toBe(tpl?.deletedAt?.getTime());
  });

  it('the web delete still flags the lifter, their routines and their friends', async () => {
    const kept = await lifterWithRows('web-kept');
    const gone = await lifterWithRows('web-gone');
    const beforeMs = Date.now() - 1000;

    const res = await fetch(`${baseUrl}/api/users/${gone.userId}`, { method: 'DELETE' });
    expect(res.status).toBe(200);

    expect((await prisma.user.findUnique({ where: { id: gone.userId } }))?.deletedAt).not.toBeNull();
    expect((await prisma.workoutTemplate.findUnique({ where: { id: gone.templateId } }))?.deletedAt).not.toBeNull();
    expect((await prisma.friend.findUnique({ where: { id: gone.friendId } }))?.deletedAt).not.toBeNull();
    expect((await prisma.workoutTemplate.findUnique({ where: { id: kept.templateId } }))?.deletedAt).toBeNull();
    expect(await listedTemplateIds()).not.toContain(gone.templateId);

    const pull = await pullSince(beforeMs);
    expect(pull.templates.find((t) => t.id === gone.templateId)?.deletedAtMs).toEqual(expect.any(Number));
    expect(pull.friends.find((f) => f.id === gone.friendId)?.deletedAtMs).toEqual(expect.any(Number));
  });

  it('removing and sweeping leave workout history and the training program of the lifter as they were', async () => {
    const gone = await lifterWithRows('history');
    const partner = await lifterWithRows('history-partner');
    const exercise = await prisma.exercise.findFirst({ where: { deletedAt: null } });
    const sessionId = `session-${gone.userId}`;
    await prisma.workoutSession.create({
      data: { id: sessionId, userId: gone.userId, templateId: gone.templateId, completedAt: new Date() },
    });
    for (const userId of [gone.userId, partner.userId]) {
      await prisma.setLog.create({
        data: { sessionId, userId, exerciseId: exercise!.id, setNumber: 1, weightLb: 10, repsCompleted: 5, volumeLb: 50 },
      });
    }
    const programId = randomUUID();
    await prisma.trainingProgram.create({
      data: {
        id: programId, userId: gone.userId, name: 'Block', createdAt: new Date(),
        days: { create: [{ week: 1, day: 1, templateId: gone.templateId }] },
      },
    });
    const snapshot = async () => ({
      session: await prisma.workoutSession.findUnique({ where: { id: sessionId } }),
      sets: await prisma.setLog.findMany({ where: { sessionId }, orderBy: { id: 'asc' } }),
      program: await prisma.trainingProgram.findUnique({ where: { id: programId }, include: { days: true } }),
    });
    const before = await snapshot();

    expect((await fetch(`${baseUrl}/api/users/${gone.userId}`, { method: 'DELETE' })).status).toBe(200);
    await sweepOrphanedLifterRows(prisma);

    expect(await snapshot()).toEqual(before);
    expect((await prisma.workoutTemplate.findUnique({ where: { id: partner.templateId } }))?.deletedAt).toBeNull();
  });

  it('accepts a pushed program of a lifter the same push removes', async () => {
    const gone = await lifterWithRows('program-push');
    const programId = randomUUID();
    const now = Date.now() + 1;
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'tonal-test-1',
        pushedAtMs: now,
        users: [{ id: gone.userId, name: 'Lifter program-push', updatedAtMs: now, deletedAtMs: now }],
        templates: [{ id: gone.templateId, userId: gone.userId, name: 'Day', blocksJson: '[]', updatedAtMs: now, deletedAtMs: now }],
        programs: [{ id: programId, userId: gone.userId, name: 'Block', weeks: [[gone.templateId]], createdAtMs: now }],
      }),
    });
    expect(res.status).toBe(200);
    expect(((await res.json()) as { rejectedPrograms?: string[] }).rejectedPrograms ?? []).toEqual([]);
    expect(await prisma.trainingProgram.findUnique({ where: { id: programId } })).not.toBeNull();
  });

  it('gives a deleted lifter no shared routine', async () => {
    const gone = await lifterWithRows('import', true);
    const eventId = `event-${gone.userId}`;
    await prisma.friendActivity.create({
      data: { eventId, friendPubkeyHex: 'hex', kind: 30102, createdAt: new Date(), contentJson: '{"name":"Shared","blocks":[]}' },
    });
    const res = await fetch(`${baseUrl}/api/friends/import-routine/${gone.userId}/${eventId}`, { method: 'POST' });
    expect(res.status).toBe(400);
    expect(await prisma.workoutTemplate.count({ where: { userId: gone.userId } })).toBe(1);
  });

  it('counts no archived routines for a deleted lifter', async () => {
    const gone = await lifterWithRows('archived', true);
    await prisma.workoutTemplate.update({ where: { id: gone.templateId }, data: { archivedAt: new Date() } });
    expect((await getUserWorkouts(gone.userId)).archivedTemplateCount).toBe(0);
  });

  it('still lists and keeps a routine whose owner is unknown', async () => {
    // No way in under foreign keys; a damaged or hand-edited database must still show its routines.
    const url = process.env.DATABASE_URL!;
    const raw = new PrismaClient({ datasources: { db: { url: `${url}${url.includes('?') ? '&' : '?'}connection_limit=1` } } });
    const id = `tpl-unknown-${Date.now()}`;
    const userId = `nobody-${Date.now()}`;
    try {
      await raw.$executeRawUnsafe('PRAGMA foreign_keys = OFF');
      await raw.workoutTemplate.create({ data: { id, userId, name: 'Unowned', blocksJson: '[]' } });
      expect(await listedTemplateIds()).toContain(id);
      expect(await stateTemplateIds()).toContain(id);
      expect((await getUserWorkouts(userId)).templates.map((t) => t.id)).toEqual([id]);
      await sweepOrphanedLifterRows(prisma);
      expect((await prisma.workoutTemplate.findUnique({ where: { id } }))?.deletedAt).toBeNull();
    } finally {
      await raw.workoutTemplate.deleteMany({ where: { id } });
      await raw.$disconnect();
    }
  });
});
