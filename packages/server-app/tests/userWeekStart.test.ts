import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ensureUserColumns } from '../src/server/services/schemaUpgrade';

// Per-profile week start (history): synced from the kiosk, optional for older kiosks.
describe('User weekStart sync', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const userId = `week-start-user-${Date.now()}`;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.user.delete({ where: { id: userId } }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
  });

  const push = (user: Record<string, unknown>) =>
    fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId: 'week-start-test', users: [{ id: userId, name: 'Weeks', ...user }] }),
    });
  const pulledUser = async (path: string, init?: RequestInit) => {
    const res = await fetch(`${baseUrl}${path}`, init);
    expect(res.status).toBe(200);
    const body = (await res.json()) as { users: Array<{ id: string; weekStart?: number | null }> };
    return body.users.find((u) => u.id === userId);
  };

  it('stores it on push, returns it on pull and restore, and keeps it when a push omits it', async () => {
    expect(await ensureUserColumns(prisma)).toEqual([]);
    expect((await push({ weekStart: 2, updatedAtMs: Date.now() })).status).toBe(200);
    expect((await pulledUser('/api/sync/pull?since=0'))?.weekStart).toBe(2);
    expect((await pulledUser('/api/sync/restore-bundle'))?.weekStart).toBe(2);
    expect((await pulledUser('/api/state'))?.weekStart).toBe(2);

    // An older kiosk without the field renames the profile but leaves the week start alone.
    expect((await push({ name: 'Renamed', updatedAtMs: Date.now() + 1000 })).status).toBe(200);
    const kept = await prisma.user.findUniqueOrThrow({ where: { id: userId } });
    expect(kept.name).toBe('Renamed');
    expect(kept.weekStart).toBe(2);

    expect((await push({ weekStart: 9, updatedAtMs: Date.now() + 2000 })).status).toBe(400);
  });

  it('a lifter profile snapshot creates a missing profile with its week start, and never changes one it has', async () => {
    const snapshotId = `week-start-snapshot-${Date.now()}`;
    const pushSnapshot = (weekStart: number) =>
      fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'week-start-test',
          lifterProfiles: [{ id: snapshotId, name: 'Snapshot', weekStart, updatedAtMs: Date.now() }],
        }),
      });
    try {
      expect((await pushSnapshot(3)).status).toBe(200);
      expect((await prisma.user.findUniqueOrThrow({ where: { id: snapshotId } })).weekStart).toBe(3);
      expect((await pushSnapshot(5)).status).toBe(200);
      expect((await prisma.user.findUniqueOrThrow({ where: { id: snapshotId } })).weekStart).toBe(3);
    } finally {
      await prisma.user.delete({ where: { id: snapshotId } }).catch(() => {});
    }
  });

  it('PATCH /api/users/:id sets it, keeps it when omitted or null, and rejects out-of-range days', async () => {
    // Its own user, so the test also passes when run alone (-t).
    await prisma.user.upsert({
      where: { id: userId },
      create: { id: userId, name: 'Weeks' },
      update: { deletedAt: null },
    });
    const patch = (body: Record<string, unknown>) =>
      fetch(`${baseUrl}/api/users/${userId}`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      });
    const res = await patch({ weekStart: 1 });
    expect(res.status).toBe(200);
    expect(((await res.json()) as { weekStart: number }).weekStart).toBe(1);
    expect((await patch({ name: 'Weeks' })).status).toBe(200);
    expect((await prisma.user.findUniqueOrThrow({ where: { id: userId } })).weekStart).toBe(1);
    const withNull = await patch({ weekStart: null, name: 'Weeks Null' });
    expect(withNull.status).toBe(200);
    expect(((await withNull.json()) as { name: string; weekStart: number }).weekStart).toBe(1);
    expect((await prisma.user.findUniqueOrThrow({ where: { id: userId } })).name).toBe('Weeks Null');
    expect((await patch({ weekStart: 0 })).status).toBe(400);
    expect((await prisma.user.findUniqueOrThrow({ where: { id: userId } })).weekStart).toBe(1);
  });

  it('POST /api/users takes a week start; left out or null stores none, as on the kiosk', async () => {
    const created: string[] = [];
    const post = async (body: Record<string, unknown>) => {
      const res = await fetch(`${baseUrl}/api/users`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      });
      const json = (await res.json()) as { id?: string; weekStart?: number | null };
      if (json.id) created.push(json.id);
      return { status: res.status, json };
    };
    try {
      expect(await post({ name: 'Week Seven', weekStart: 7 })).toMatchObject({ status: 201, json: { weekStart: 7 } });
      expect(await post({ name: 'Week Spelled', weekStart: 2.0 })).toMatchObject({ status: 201, json: { weekStart: 2 } });
      expect(await post({ name: 'Week Null', weekStart: null })).toMatchObject({ status: 201, json: { weekStart: null } });
      expect(await post({ name: 'Week Omitted' })).toMatchObject({ status: 201, json: { weekStart: null } });
      for (const bad of [0, 8, 2.5, '2']) {
        expect((await post({ name: 'Week Bad', weekStart: bad })).status).toBe(400);
      }
    } finally {
      await prisma.user.deleteMany({ where: { id: { in: created } } });
    }
  });
});
