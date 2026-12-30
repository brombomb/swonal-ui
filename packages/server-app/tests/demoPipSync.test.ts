import fs from 'fs';
import os from 'os';
import path from 'path';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import WebSocket from 'ws';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { invalidateRuntimeSettingsCache, setDemoPipEnabled } from '../src/server/services/runtimeSettings';

// The form demo video setting is per profile and syncs with it: a change from the phone must reach
// the kiosks' delta pulls and win over an older kiosk copy of the profile.
describe('PATCH /api/users/:id/demo-pip and sync', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const userId = `demo-pip-sync-user-${Date.now()}`;
  // The setting lives in the runtime settings file: keep it off the real one.
  let settingsFile: string;
  let previousSettingsFile: string | undefined;

  beforeAll(async () => {
    previousSettingsFile = process.env.SWONAL_SETTINGS_FILE;
    settingsFile = path.join(os.tmpdir(), `swonal-demo-pip-test-settings-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.user.delete({ where: { id: userId } }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
    if (previousSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = previousSettingsFile;
    invalidateRuntimeSettingsCache();
    fs.rmSync(settingsFile, { force: true });
  });

  const patchDemoPip = (id: string, enabled: boolean) =>
    fetch(`${baseUrl}/api/users/${encodeURIComponent(id)}/demo-pip`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled }),
    });

  it('moves the profile revision, so a delta pull carries it and an older kiosk push does not undo it', async () => {
    // The profile was last changed a minute ago, and the kiosk has synced since.
    const lastChange = new Date(Date.now() - 60_000);
    await prisma.user.create({ data: { id: userId, name: 'Demo Pip' } });
    await prisma.user.update({ where: { id: userId }, data: { updatedAt: lastChange } });
    const cursor = Date.now();
    await new Promise((r) => setTimeout(r, 5));

    const res = await patchDemoPip(userId, false);
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({ enabled: false });

    const pull = await fetch(`${baseUrl}/api/sync/pull?since=${cursor}`);
    expect(pull.status).toBe(200);
    const body = (await pull.json()) as { users: Array<{ id: string; demoPipEnabled: boolean; updatedAtMs: number }> };
    const pulled = body.users.find((u) => u.id === userId);
    expect(pulled?.demoPipEnabled).toBe(false);
    expect(pulled!.updatedAtMs).toBeGreaterThanOrEqual(cursor);

    // The kiosk then pushes its copy of the profile from an edit made before the phone's change.
    const push = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        deviceId: 'demo-pip-test',
        users: [{ id: userId, name: 'Demo Pip', demoPipEnabled: true, updatedAtMs: cursor - 1 }],
      }),
    });
    expect(push.status).toBe(200);
    const get = await fetch(`${baseUrl}/api/users/${userId}/demo-pip`);
    expect(await get.json()).toEqual({ enabled: false });
  });

  it('moves the revision past a stored one that is ahead of the clock', async () => {
    const id = `demo-pip-ahead-${Date.now()}`;
    const ahead = new Date(Date.now() + 60_000);
    await prisma.user.create({ data: { id, name: 'Ahead' } });
    await prisma.user.update({ where: { id }, data: { updatedAt: ahead } });
    try {
      expect((await patchDemoPip(id, false)).status).toBe(200);
      const after = await prisma.user.findUnique({ where: { id } });
      expect(after!.updatedAt.getTime()).toBe(ahead.getTime() + 1);
    } finally {
      await prisma.user.delete({ where: { id } });
    }
  });

  it('returns 404 and broadcasts nothing when the profile is deleted while the change is made', async () => {
    const id = `demo-pip-racing-${Date.now()}`;
    const deleted = await prisma.user.create({ data: { id, name: 'Racing', deletedAt: new Date() } });
    // The lookup still sees the profile live, as it would just before a concurrent delete.
    const find = vi.spyOn(prisma.user, 'findFirst').mockResolvedValueOnce({ ...deleted, deletedAt: null });
    try {
      expect((await patchDemoPip(id, false)).status).toBe(404);
      const after = await prisma.user.findUnique({ where: { id } });
      expect(after!.updatedAt.getTime()).toBe(deleted.updatedAt.getTime());
    } finally {
      find.mockRestore();
      await prisma.user.delete({ where: { id } });
    }
  });

  it('broadcasts the stored value when a later change lands while the revision is written', async () => {
    const id = `demo-pip-order-${Date.now()}`;
    await prisma.user.create({ data: { id, name: 'Order' } });
    const ws = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    const events: Array<{ type: string; userId?: string; enabled?: boolean }> = [];
    ws.on('message', (data) => events.push(JSON.parse(data.toString())));
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    const write = prisma.user.updateMany.bind(prisma.user);
    const update = vi.spyOn(prisma.user, 'updateMany').mockImplementationOnce(((args: Parameters<typeof write>[0]) => {
      setDemoPipEnabled(id, true); // the second toggle, between this request's write and its broadcast
      return write(args);
    }) as typeof prisma.user.updateMany);
    try {
      expect((await patchDemoPip(id, false)).status).toBe(200);
      await vi.waitFor(() => expect(events.some((e) => e.type === 'demo_pip_updated' && e.userId === id)).toBe(true));
      expect(events.filter((e) => e.type === 'demo_pip_updated' && e.userId === id).map((e) => e.enabled)).toEqual([true]);
    } finally {
      update.mockRestore();
      ws.close();
      await prisma.user.delete({ where: { id } });
    }
  });

  it('returns 404 for an unknown or deleted profile', async () => {
    expect((await patchDemoPip(`demo-pip-missing-${Date.now()}`, false)).status).toBe(404);
    const deletedId = `demo-pip-deleted-${Date.now()}`;
    await prisma.user.create({ data: { id: deletedId, name: 'Gone', deletedAt: new Date() } });
    try {
      expect((await patchDemoPip(deletedId, false)).status).toBe(404);
    } finally {
      await prisma.user.delete({ where: { id: deletedId } }).catch(() => {});
    }
  });
});
