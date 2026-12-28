import fs from 'fs';
import os from 'os';
import path from 'path';
import WebSocket from 'ws';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';
import { ensureUserColumns } from '../src/server/services/schemaUpgrade';
import { SCREEN_PREFS_MAX_CHARS } from '../src/server/utils/screenPrefs';
import {
  DEFAULT_WORKOUT_SCREEN,
  WORKOUT_SCREEN_CARDS,
  WorkoutScreenPrefs,
  WorkoutScreenSaver,
  cycleCardMode,
  modeOfCard,
  withCardMode,
} from '../src/client/src/utils/workoutScreen';

// Per-profile Workout Screen layout (Stage 1b): synced with the profile, edited from the Companion.
describe('Workout Screen layout sync and Companion routes', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let wsUrl: string;
  const userId = `screen-prefs-user-${Date.now()}`;
  // A pushed profile writes its demo-PiP flag to the runtime settings file: keep it off the real one.
  let settingsFile: string;
  let previousSettingsFile: string | undefined;

  const hidden = { v: 1, cards: { upNext: { mode: 'hidden' } } };
  const compact = { v: 1, cards: { upNext: { mode: 'compact' }, audio: { mode: 'button' } } };

  beforeAll(async () => {
    previousSettingsFile = process.env.SWONAL_SETTINGS_FILE;
    settingsFile = path.join(os.tmpdir(), `swonal-screen-prefs-settings-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    wsUrl = `ws://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.user.deleteMany({ where: { id: { startsWith: 'screen-prefs-' } } }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
    if (previousSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = previousSettingsFile;
    invalidateRuntimeSettingsCache();
    fs.rmSync(settingsFile, { force: true });
  });

  const push = (user: Record<string, unknown>, id = userId) =>
    fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId: 'screen-prefs-test', users: [{ id, name: 'Screens', ...user }] }),
    });
  const pulledUser = async (url: string, id = userId, init?: RequestInit) => {
    const res = await fetch(`${baseUrl}${url}`, init);
    expect(res.status).toBe(200);
    const body = (await res.json()) as { users: Array<{ id: string; screenPrefs?: unknown }> };
    return body.users.find((u) => u.id === id);
  };
  const stored = async (id = userId) =>
    (await prisma.user.findUniqueOrThrow({ where: { id } })).screenPrefsJson;
  const route = (id: string, init?: RequestInit) => fetch(`${baseUrl}/api/users/${encodeURIComponent(id)}/screen-prefs`, init);
  const patch = (id: string, body: unknown) =>
    route(id, { method: 'PATCH', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });

  const layoutOf = async (id = userId) => {
    const u = await prisma.user.findUniqueOrThrow({ where: { id } });
    return { prefs: u.screenPrefsJson ? JSON.parse(u.screenPrefsJson) : null, at: u.screenPrefsUpdatedAtMs };
  };
  // Every push below uses the server's own now for the profile revision, as a kiosk with a correct clock does.
  const now = () => Date.now();

  it('stores it on push and returns it with its revision on pull and restore; an older kiosk keeps it', async () => {
    expect(await ensureUserColumns(prisma)).toEqual([]);
    const at = now();
    expect((await push({ screenPrefs: hidden, screenPrefsUpdatedAtMs: at, updatedAtMs: now() })).status).toBe(200);
    expect(await layoutOf()).toEqual({ prefs: hidden, at });
    const pull = (await (await fetch(`${baseUrl}/api/sync/pull?since=0`)).json()) as {
      screenPrefsSync?: boolean;
      users: Array<{ id: string; screenPrefs?: unknown; screenPrefsUpdatedAtMs?: number | null }>;
    };
    expect(pull.screenPrefsSync).toBe(true);
    expect(pull.users.find((u) => u.id === userId)).toMatchObject({ screenPrefs: hidden, screenPrefsUpdatedAtMs: at });
    expect((await pulledUser('/api/sync/restore-bundle'))?.screenPrefs).toEqual(hidden);

    // An older kiosk without the field renames the profile but leaves the layout alone; null does the same.
    expect((await push({ name: 'Renamed', updatedAtMs: now() })).status).toBe(200);
    expect((await prisma.user.findUniqueOrThrow({ where: { id: userId } })).name).toBe('Renamed');
    expect(await layoutOf()).toEqual({ prefs: hidden, at });
    expect((await push({ screenPrefs: null, updatedAtMs: now() })).status).toBe(200);
    expect(await layoutOf()).toEqual({ prefs: hidden, at });

    // A value that isn't a layout is dropped (the layout kept) without failing the rest of the push.
    for (const bad of [{ cards: {} }, { v: 1 }, { v: '1', cards: {} }, { v: 1, cards: [] }, 'x', 7, { v: 1, cards: { x: 'a'.repeat(SCREEN_PREFS_MAX_CHARS) } }]) {
      const res = await push({ name: 'Still Synced', screenPrefs: bad, screenPrefsUpdatedAtMs: now() + 1, updatedAtMs: now() });
      expect(res.status).toBe(200);
    }
    expect((await prisma.user.findUniqueOrThrow({ where: { id: userId } })).name).toBe('Still Synced');
    expect(await layoutOf()).toEqual({ prefs: hidden, at });
  });

  it('merges the layout by its own revision, whatever happens to the rest of the profile', async () => {
    const id = `screen-prefs-lww-${Date.now()}`;
    const t0 = now();
    expect((await push({ screenPrefs: hidden, screenPrefsUpdatedAtMs: t0, updatedAtMs: now() }, id)).status).toBe(200);
    // The Companion changes it.
    expect((await patch(id, { screenPrefs: compact })).status).toBe(200);
    const fromPhone = await layoutOf(id);
    expect(fromPhone.prefs).toEqual(compact);
    expect(fromPhone.at!).toBeGreaterThan(t0);

    // Then the kiosk pushes an unrelated, newer profile edit (theme) carrying its older stored layout:
    // the profile edit applies, the layout stays the Companion's.
    expect((await push({ themeMode: 'light', screenPrefs: hidden, screenPrefsUpdatedAtMs: t0, updatedAtMs: now() }, id)).status).toBe(200);
    expect((await prisma.user.findUniqueOrThrow({ where: { id } })).themeMode).toBe('light');
    expect(await layoutOf(id)).toEqual(fromPhone);

    // A newer layout from a kiosk whose copy of the profile is older still lands. The profile's updatedAt stays
    // (a layout write must not win profile LWW); screenPrefsChangedAt brings it into delta pulls.
    const before = (await prisma.user.findUniqueOrThrow({ where: { id } })).updatedAt.getTime();
    const sinceBefore = Date.now() - 1;
    const later = fromPhone.at! + 1;
    expect((await push({ themeMode: 'dark', screenPrefs: hidden, screenPrefsUpdatedAtMs: later, updatedAtMs: 1 }, id)).status).toBe(200);
    const after = await prisma.user.findUniqueOrThrow({ where: { id } });
    expect(after.themeMode).toBe('light');
    expect(await layoutOf(id)).toEqual({ prefs: hidden, at: later });
    expect(after.updatedAt.getTime()).toBe(before);
    expect(after.screenPrefsChangedAt!.getTime()).toBeGreaterThanOrEqual(sinceBefore);
    expect((await pulledUser(`/api/sync/pull?since=${sinceBefore}`, id))?.screenPrefs).toEqual(hidden);
    // Equal revision: the stored one stays.
    expect((await push({ screenPrefs: compact, screenPrefsUpdatedAtMs: later, updatedAtMs: now() }, id)).status).toBe(200);
    expect(await layoutOf(id)).toEqual({ prefs: hidden, at: later });
  });

  it('a Companion layout change keeps the profile revision, so a kiosk edit made before it still lands', async () => {
    const id = `screen-prefs-theme-${Date.now()}`;
    expect((await push({ themeMode: 'dark', updatedAtMs: now() }, id)).status).toBe(200);
    const synced = (await prisma.user.findUniqueOrThrow({ where: { id } })).updatedAt.getTime();
    // T0: the lifter changes their theme on the kiosk (not pushed yet). T1: the Companion changes the layout.
    const t0 = Math.max(now(), synced);
    await new Promise((resolve) => setTimeout(resolve, 5));
    expect((await patch(id, { screenPrefs: compact })).status).toBe(200);
    expect((await prisma.user.findUniqueOrThrow({ where: { id } })).updatedAt.getTime()).toBe(synced);
    // The kiosk's delayed push of the T0 theme edit wins profile LWW and keeps the Companion's layout.
    expect((await push({ themeMode: 'light', updatedAtMs: t0 }, id)).status).toBe(200);
    const after = await prisma.user.findUniqueOrThrow({ where: { id } });
    expect(after.themeMode).toBe('light');
    expect(JSON.parse(after.screenPrefsJson!)).toEqual(compact);
  });

  it('a Companion change wins over a kiosk clock running ahead', async () => {
    const id = `screen-prefs-skew-${Date.now()}`;
    const ahead = now() + 60 * 60 * 1000;
    expect((await push({ screenPrefs: hidden, screenPrefsUpdatedAtMs: ahead, updatedAtMs: now() }, id)).status).toBe(200);
    expect((await patch(id, { screenPrefs: compact })).status).toBe(200);
    // Stamped after the stored revision, not at the server's (earlier) now.
    expect(await layoutOf(id)).toEqual({ prefs: compact, at: ahead + 1 });
    // The kiosk's pull then sees a newer layout revision than its own.
    const pulled = (await (await fetch(`${baseUrl}/api/sync/pull?since=0`)).json()) as {
      users: Array<{ id: string; screenPrefsUpdatedAtMs?: number }>;
    };
    expect(pulled.users.find((u) => u.id === id)?.screenPrefsUpdatedAtMs).toBe(ahead + 1);
  });

  it('a pull carries null for a profile never set, which an older kiosk ignores', async () => {
    const plainId = `screen-prefs-plain-${Date.now()}`;
    expect((await push({ updatedAtMs: now() }, plainId)).status).toBe(200);
    expect(await layoutOf(plainId)).toEqual({ prefs: null, at: null });
    const pulled = await pulledUser('/api/sync/pull?since=0', plainId);
    expect(pulled).toMatchObject({ screenPrefs: null, screenPrefsUpdatedAtMs: null });
  });

  it('passes cards and modes it does not know through untouched, on push and from the Companion', async () => {
    const fromNewerKiosk = {
      v: 1,
      cards: { heartRate: { mode: 'compact', slot: 'topBar' }, audio: { mode: 'mini' } },
      theme: 'slate-studio',
    };
    const current = (await layoutOf()).at ?? 0;
    expect((await push({ screenPrefs: fromNewerKiosk, screenPrefsUpdatedAtMs: Math.max(now(), current + 1), updatedAtMs: now() })).status).toBe(200);
    expect((await pulledUser('/api/sync/pull?since=0'))?.screenPrefs).toEqual(fromNewerKiosk);
    const fromNewerCompanion = { v: 2, cards: { upNext: { mode: 'hidden', size: 'tiny' } } };
    expect((await patch(userId, { screenPrefs: fromNewerCompanion })).status).toBe(200);
    expect(await (await route(userId)).json()).toEqual({ screenPrefs: fromNewerCompanion });
  });

  it('PATCHes at once each get their own later revision, retrying a stale read', async () => {
    const id = `screen-prefs-race-${Date.now()}`;
    await prisma.user.create({ data: { id, name: 'Race' } });
    expect((await patch(id, { screenPrefs: hidden })).status).toBe(200);
    const first = (await layoutOf(id)).at!;
    // The next PATCH's first read is stale (as if another PATCH landed right after it): without the
    // compare-and-set it would overwrite that other write; with it, it reads again and stamps after it.
    const realFindFirst = prisma.user.findFirst.bind(prisma.user);
    const spy = vi.spyOn(prisma.user, 'findFirst');
    spy.mockImplementationOnce((async () => ({ screenPrefsUpdatedAtMs: first - 1, updatedAt: new Date(0) })) as never);
    spy.mockImplementation(realFindFirst as never);
    try {
      expect((await patch(id, { screenPrefs: compact })).status).toBe(200);
      expect(spy.mock.calls.length).toBeGreaterThanOrEqual(2);
    } finally {
      spy.mockRestore();
    }
    const second = await layoutOf(id);
    expect(second.prefs).toEqual(compact);
    expect(second.at!).toBeGreaterThan(first);

    // A profile edit lands between the PATCH's read and its write: the write must not wind its updatedAt back
    // to the value it read.
    let staleAt = 0;
    const edited = vi.spyOn(prisma.user, 'findFirst');
    edited.mockImplementationOnce((async (args: Parameters<typeof prisma.user.findFirst>[0]) => {
      const read = (await realFindFirst(args)) as { updatedAt: Date } | null;
      staleAt = read!.updatedAt.getTime();
      await new Promise((resolve) => setTimeout(resolve, 5));
      await prisma.user.update({ where: { id }, data: { name: 'Edited Meanwhile' } });
      return read;
    }) as never);
    edited.mockImplementation(realFindFirst as never);
    try {
      expect((await patch(id, { screenPrefs: hidden })).status).toBe(200);
      expect(edited.mock.calls.length).toBeGreaterThanOrEqual(2);
    } finally {
      edited.mockRestore();
    }
    const afterEdit = await prisma.user.findUniqueOrThrow({ where: { id } });
    expect(afterEdit.name).toBe('Edited Meanwhile');
    expect(JSON.parse(afterEdit.screenPrefsJson!)).toEqual(hidden);
    expect(afterEdit.updatedAt.getTime()).toBeGreaterThan(staleAt);

    // Several at once: each lands on its own later revision, and the last stored is one of them.
    const values = [0, 1, 2, 3, 4].map((n) => ({ v: 1, cards: { upNext: { mode: n % 2 ? 'hidden' : 'compact' }, n: { i: n } } }));
    const before = (await layoutOf(id)).at!;
    // The clock stands still, so only the compare-and-set can give each write its own revision.
    const clock = vi.spyOn(Date, 'now').mockReturnValue(before);
    try {
      const results = await Promise.all(values.map((v) => patch(id, { screenPrefs: v })));
      expect(results.map((r) => r.status)).toEqual([200, 200, 200, 200, 200]);
    } finally {
      clock.mockRestore();
    }
    const stored = await layoutOf(id);
    expect(values).toContainEqual(stored.prefs);
    expect(stored.at).toBe(before + 5);
  });

  it('GET and PATCH /api/users/:id/screen-prefs validate, store a new revision, and tell clients', async () => {
    const freshId = `screen-prefs-fresh-${Date.now()}`;
    await prisma.user.create({ data: { id: freshId, name: 'Fresh' } });
    // Never set: null (the Companion shows today's screen), unlike a reset.
    expect(await (await route(freshId)).json()).toEqual({ screenPrefs: null });
    expect((await route('screen-prefs-nobody')).status).toBe(404);
    expect((await patch('screen-prefs-nobody', { screenPrefs: hidden })).status).toBe(404);
    for (const bad of [
      {},
      { screenPrefs: null },
      { screenPrefs: 'x' },
      { screenPrefs: [] },
      { screenPrefs: { v: 1 } },
      { screenPrefs: { cards: {} } },
      { screenPrefs: { v: 0, cards: {} } },
      { screenPrefs: { v: 1.5, cards: {} } },
      { screenPrefs: { v: 1, cards: [] } },
      { screenPrefs: { v: 1, cards: { x: 'a'.repeat(SCREEN_PREFS_MAX_CHARS) } } },
      // A lone surrogate counts differently here and on the kiosk: refused on both.
      { screenPrefs: { v: 1, cards: { x: { mode: '\ud800' } } } },
    ]) {
      expect((await patch(freshId, bad)).status, JSON.stringify(bad).slice(0, 60)).toBe(400);
    }
    expect(await layoutOf(freshId)).toEqual({ prefs: null, at: null });

    const browser = new WebSocket(`${wsUrl}/ws`);
    const kiosk = new WebSocket(`${wsUrl}/ws/sync`);
    await Promise.all(
      [browser, kiosk].map(
        (ws) =>
          new Promise<void>((resolve, reject) => {
            ws.once('open', () => resolve());
            ws.once('error', reject);
          })
      )
    );
    const seen: Array<Record<string, unknown>> = [];
    browser.on('message', (raw) => {
      const msg = JSON.parse(raw.toString()) as Record<string, unknown>;
      if (msg.type === 'screen_prefs_updated') seen.push(msg);
    });
    const received = (ws: WebSocket, type: string) =>
      new Promise<Record<string, unknown>>((resolve, reject) => {
        const t = setTimeout(() => reject(new Error(`Timed out waiting for ${type}`)), 4000);
        ws.on('message', (raw) => {
          const msg = JSON.parse(raw.toString()) as Record<string, unknown>;
          if (msg.type === type) {
            clearTimeout(t);
            resolve(msg);
          }
        });
      });
    const settle = () => new Promise((resolve) => setTimeout(resolve, 300));
    try {
      const sinceBefore = Date.now() - 1;
      const browserGot = received(browser, 'screen_prefs_updated');
      const kioskPoked = received(kiosk, 'sync_poke');
      const res = await patch(freshId, { screenPrefs: hidden });
      expect(res.status).toBe(200);
      expect(await res.json()).toEqual({ screenPrefs: hidden });
      expect(await browserGot).toEqual({ type: 'screen_prefs_updated', userId: freshId, screenPrefs: hidden });
      await kioskPoked;
      expect((await layoutOf(freshId)).prefs).toEqual(hidden);
      // A new profile revision: an incremental pull from before the change carries it.
      expect((await pulledUser(`/api/sync/pull?since=${sinceBefore}`, freshId))?.screenPrefs).toEqual(hidden);

      // A kiosk's push that changes the layout tells the Companion; one that sends the same layout again doesn't.
      const stamp = (await layoutOf(freshId)).at! + 1;
      seen.length = 0;
      expect((await push({ screenPrefs: compact, screenPrefsUpdatedAtMs: stamp, updatedAtMs: now() }, freshId)).status).toBe(200);
      await settle();
      expect(seen).toEqual([{ type: 'screen_prefs_updated', userId: freshId, screenPrefs: compact }]);
      // A layout-only change (the kiosk's copy of the profile is older) still pokes the other kiosks to pull it.
      const layoutOnlyPoke = received(kiosk, 'sync_poke');
      expect((await push({ screenPrefs: hidden, screenPrefsUpdatedAtMs: stamp + 1, updatedAtMs: 1 }, freshId)).status).toBe(200);
      await layoutOnlyPoke;
      expect(seen.at(-1)).toEqual({ type: 'screen_prefs_updated', userId: freshId, screenPrefs: hidden });
      seen.length = 0;
      seen.length = 0;
      expect((await push({ screenPrefs: hidden, screenPrefsUpdatedAtMs: stamp + 2, updatedAtMs: now() }, freshId)).status).toBe(200);
      await settle();
      expect(seen).toEqual([]);

      // Reset is stored (not null), so GET can tell it from never set.
      expect((await patch(freshId, { screenPrefs: { v: 1, cards: {} } })).status).toBe(200);
      expect(await (await route(freshId)).json()).toEqual({ screenPrefs: { v: 1, cards: {} } });

      // A deleted profile: no GET, and a push that changes its layout tells nobody.
      await prisma.user.update({ where: { id: freshId }, data: { deletedAt: new Date() } });
      expect((await route(freshId)).status).toBe(404);
      seen.length = 0;
      const deletedAtMs = Date.now();
      const newerThanStored = (await layoutOf(freshId)).at! + 1;
      expect(
        (
          await push(
            { screenPrefs: hidden, screenPrefsUpdatedAtMs: newerThanStored, updatedAtMs: 1, deletedAtMs },
            freshId
          )
        ).status
      ).toBe(200);
      await settle();
      expect(seen).toEqual([]);
    } finally {
      browser.close();
      kiosk.close();
    }
  });
});

describe('Workout Screen layout in backups', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let settingsFile: string;
  let previousSettingsFile: string | undefined;
  const id = `screen-prefs-backup-${Date.now()}`;
  // A card this build doesn't know: kept as it is, with no server change needed.
  const layout = { v: 1, cards: { upNext: { mode: 'hidden' }, someNewCard: { mode: 'compact' } } };

  beforeAll(async () => {
    previousSettingsFile = process.env.SWONAL_SETTINGS_FILE;
    settingsFile = path.join(os.tmpdir(), `swonal-screen-prefs-backup-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.user.deleteMany({ where: { id } }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
    if (previousSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = previousSettingsFile;
    invalidateRuntimeSettingsCache();
    fs.rmSync(settingsFile, { force: true });
  });

  it('comes back from a SQLite backup and from a JSON restore bundle', async () => {
    await prisma.user.create({
      data: { id, name: 'Backed up', screenPrefsJson: JSON.stringify(layout), screenPrefsUpdatedAtMs: 5_000 },
    });
    const snapshot = await (await fetch(`${baseUrl}/api/admin/backup/db`)).arrayBuffer();
    const bundle = await (await fetch(`${baseUrl}/api/admin/restore/json`)).text();
    const restores: Array<[string, RequestInit]> = [
      ['db', { headers: { 'Content-Type': 'application/octet-stream' }, body: new Uint8Array(snapshot) }],
      ['json', { headers: { 'Content-Type': 'application/json' }, body: bundle }],
    ];
    for (const [kind, init] of restores) {
      await prisma.user.delete({ where: { id } });
      const res = await fetch(`${baseUrl}/api/admin/restore/${kind}`, { method: 'POST', ...init });
      expect(res.status, kind).toBe(200);
      const user = await prisma.user.findUniqueOrThrow({ where: { id } });
      expect(JSON.parse(user.screenPrefsJson ?? 'null'), kind).toEqual(layout);
      expect(user.screenPrefsUpdatedAtMs, kind).toBe(5_000);
    }
  });
});

describe('Workout Screen layout: revisions and starter profiles', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let settingsFile: string;
  let previousSettingsFile: string | undefined;
  const starter = '22222222-2222-4222-8222-222222222222';
  const odd = `screen-prefs-odd-${Date.now()}`;
  const layout = { v: 1, cards: { upNext: { mode: 'hidden' } } };

  beforeAll(async () => {
    previousSettingsFile = process.env.SWONAL_SETTINGS_FILE;
    settingsFile = path.join(os.tmpdir(), `swonal-screen-prefs-starter-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.user.deleteMany({ where: { id: { in: [starter, odd] } } }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
    if (previousSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = previousSettingsFile;
    invalidateRuntimeSettingsCache();
    fs.rmSync(settingsFile, { force: true });
  });

  type Pulled = { users: Array<{ id: string; screenPrefs?: unknown; screenPrefsUpdatedAtMs?: number | null }> };
  const pulled = async (url: string, id: string) =>
    ((await (await fetch(`${baseUrl}${url}`)).json()) as Pulled).users.find((u) => u.id === id);

  it("sends a starter profile's Companion layout to kiosks and backups, and restores it", async () => {
    await prisma.user.deleteMany({ where: { id: starter } });
    await prisma.user.create({ data: { id: starter, name: 'Starter', updatedAt: new Date(0) } });
    // Untouched and with no layout, it isn't sent.
    expect(await pulled('/api/sync/pull?since=0', starter)).toBeUndefined();

    const since = Date.now() - 1;
    const res = await fetch(`${baseUrl}/api/users/${starter}/screen-prefs`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ screenPrefs: layout }),
    });
    expect(res.status).toBe(200);
    expect((await pulled('/api/sync/pull?since=0', starter))?.screenPrefs).toEqual(layout);
    expect((await pulled(`/api/sync/pull?since=${since}`, starter))?.screenPrefs).toEqual(layout);

    const bundle = await (await fetch(`${baseUrl}/api/admin/restore/json`)).text();
    await prisma.user.delete({ where: { id: starter } });
    const restored = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: bundle,
    });
    expect(restored.status).toBe(200);
    const user = await prisma.user.findUniqueOrThrow({ where: { id: starter } });
    expect(JSON.parse(user.screenPrefsJson ?? 'null')).toEqual(layout);
  });

  it("takes a kiosk's newer layout for an untouched starter profile, and nothing else of it", async () => {
    await prisma.user.deleteMany({ where: { id: starter } });
    const push = (screenPrefs: unknown, screenPrefsUpdatedAtMs: number) =>
      fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'starter',
          users: [{ id: starter, name: 'Kiosk copy', screenPrefs, screenPrefsUpdatedAtMs, updatedAtMs: 1 }],
        }),
      });
    // No such profile here: not created.
    expect((await push(layout, 5000)).status).toBe(200);
    expect(await prisma.user.findUnique({ where: { id: starter } })).toBeNull();

    await prisma.user.create({ data: { id: starter, name: 'Starter', updatedAt: new Date(0) } });
    expect((await push(layout, 5000)).status).toBe(200);
    expect((await push({ v: 1, cards: {} }, 4000)).status).toBe(200);
    const user = await prisma.user.findUniqueOrThrow({ where: { id: starter } });
    expect(JSON.parse(user.screenPrefsJson ?? 'null')).toEqual(layout);
    expect(user.name).toBe('Starter');
    expect(user.updatedAt.getTime()).toBe(0);
  });

  it('takes only a whole-number revision in range, and never sends another one', async () => {
    const push = (screenPrefsUpdatedAtMs: unknown) =>
      fetch(`${baseUrl}/api/sync/push`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          deviceId: 'odd',
          users: [{ id: odd, name: 'Odd', screenPrefs: layout, screenPrefsUpdatedAtMs, updatedAtMs: Date.now() }],
        }),
      });
    const at = async () => (await prisma.user.findUniqueOrThrow({ where: { id: odd } })).screenPrefsUpdatedAtMs;
    for (const bad of [1234.5, 1e20, Number.MAX_SAFE_INTEGER, -5]) {
      await prisma.user.deleteMany({ where: { id: odd } });
      expect((await push(bad)).status).toBe(200);
      expect(await at(), String(bad)).toBe(0);
    }
    // One already stored (an older build, an edited database): not sent on, and it doesn't pin the layout.
    for (const bad of [1234.5, 1e20]) {
      await prisma.user.update({ where: { id: odd }, data: { screenPrefsUpdatedAtMs: bad } });
      expect((await pulled('/api/sync/pull?since=0', odd))?.screenPrefsUpdatedAtMs).toBe(0);
      expect((await push(5000)).status).toBe(200);
      expect(await at()).toBe(5000);
    }
  });
});

describe('Workout Screen card list (Companion)', () => {
  // The kiosk's allow-list (WorkoutCard) is the source: the Companion must offer the same cards and modes.
  const kioskSource = fs.readFileSync(
    path.resolve(__dirname, '../../android-kiosk/app/src/main/java/com/swonal/kiosk/model/WorkoutLayout.kt'),
    'utf8'
  );

  it('matches the kiosk WorkoutCard list, modes and default', () => {
    const modeWire: Record<string, string> = {};
    for (const m of kioskSource.matchAll(/^\s+([A-Z_]+)\("([a-z]+)", \d+\)/gm)) modeWire[m[1]] = m[2];
    expect(Object.keys(modeWire).length).toBeGreaterThan(0);
    const cards = [...kioskSource.matchAll(/^\s+[A-Z_]+\("(\w+)", "[^\n]*?", listOf\(([^)]*)\)/gm)].map((m) => ({
      id: m[1],
      modes: m[2].split(',').map((s) => modeWire[s.trim().replace('CardMode.', '')]),
    }));
    expect(cards.length).toBeGreaterThan(0);
    expect(WORKOUT_SCREEN_CARDS.map((c) => ({ id: c.id, modes: c.modes.map((m) => m.id) }))).toEqual(cards);
  });

  it('edits a layout the way the kiosk stores it, keeping what it does not know', () => {
    expect(modeOfCard(DEFAULT_WORKOUT_SCREEN, 'upNext')).toBe('shown');
    const withNewer = { v: 1, cards: { heartRate: { mode: 'compact' }, audio: { mode: 'mini' } } };
    // An unknown mode reads as the default; a card set back to default is dropped.
    expect(modeOfCard(withNewer, 'audio')).toBe('shown');
    const hiddenPr = withCardMode(withNewer, 'prLine', 'hidden');
    expect(hiddenPr).toEqual({ v: 1, cards: { heartRate: { mode: 'compact' }, audio: { mode: 'mini' }, prLine: { mode: 'hidden' } } });
    expect(withCardMode(hiddenPr, 'prLine', 'shown')).toEqual(withNewer);
    expect(cycleCardMode(DEFAULT_WORKOUT_SCREEN, 'upNext')).toEqual({ v: 1, cards: { upNext: { mode: 'compact' } } });
    expect(cycleCardMode({ v: 1, cards: { upNext: { mode: 'hidden' } } }, 'upNext')).toEqual(DEFAULT_WORKOUT_SCREEN);
    // Another version's value reads as today's screen, and an edit starts a version-1 value.
    expect(modeOfCard({ v: 2, cards: { upNext: { mode: 'hidden' } } }, 'upNext')).toBe('shown');
    expect(withCardMode({ v: 2, cards: { x: {} } }, 'coach', 'hidden')).toEqual({ v: 1, cards: { coach: { mode: 'hidden' } } });
  });

  /** Lets pending promise callbacks run (instead of counting microtasks). */
  const flush = () => new Promise((resolve) => setTimeout(resolve, 0));

  /** A saver with controllable requests, clock and timers. */
  const harness = () => {
    const sent: WorkoutScreenPrefs[] = [];
    const pending: Array<(ok: boolean) => void> = [];
    const aborted: AbortSignal[] = [];
    const timers: Array<{ at: number; fn: () => void }> = [];
    const state = { reloads: 0, clock: 0 };
    const saver = new WorkoutScreenSaver(
      (p, signal) => {
        sent.push(p);
        aborted.push(signal);
        return new Promise<boolean>((resolve) => pending.push(resolve));
      },
      () => {
        state.reloads += 1;
      },
      {
        now: () => state.clock,
        schedule: (fn, ms) => {
          const timer = { at: state.clock + ms, fn };
          timers.push(timer);
          return timer;
        },
        cancel: (timer) => {
          const i = timers.indexOf(timer as (typeof timers)[number]);
          if (i >= 0) timers.splice(i, 1);
        },
        echoWaitMs: 5000,
        sendTimeoutMs: 10_000,
      }
    );
    const advance = async (ms: number) => {
      state.clock += ms;
      const due = timers.filter((t) => t.at <= state.clock);
      timers.splice(0, timers.length, ...timers.filter((t) => t.at > state.clock));
      for (const t of due) t.fn();
      await flush();
    };
    return { saver, sent, pending, aborted, state, advance, timers };
  };
  const a = { v: 1, cards: { upNext: { mode: 'compact' } } };
  const b = { v: 1, cards: { upNext: { mode: 'hidden' } } };
  const c = { v: 1, cards: {} };

  it('saves one at a time, the latest choice wins, and skips its own echoes', async () => {
    const { saver, sent, pending, state } = harness();
    const first = saver.save(a);
    void saver.save(b);
    void saver.save(c);
    // One request in flight; the taps meanwhile collapse to the latest.
    expect(sent).toEqual([a]);
    expect(saver.onRemote(a)).toBe(false); // its own echo
    pending.shift()!(true);
    await flush();
    expect(sent).toEqual([a, c]);
    pending.shift()!(true);
    expect(await first).toBe(true);
    // Waiting for the last echo: an older echo arriving late is skipped, a change from elsewhere is noted.
    expect(saver.onRemote(a)).toBe(false);
    expect(saver.onRemote({ v: 1, cards: { coach: { mode: 'hidden' } } })).toBe(false);
    expect(saver.onRemote(c)).toBe(false);
    expect(state.reloads).toBe(1); // the missed change is fetched again
    // Idle: everything applies.
    expect(saver.onRemote(b)).toBe(true);

    // A failed request reloads what is stored.
    const failed = saver.save(a);
    pending.shift()!(false);
    expect(await failed).toBe(false);
    expect(state.reloads).toBe(2);
  });

  it('stops waiting for an echo that never comes, and gives up on a request that never answers', async () => {
    const { saver, pending, aborted, state, advance } = harness();
    // The echo never comes and no other message arrives: the wait ends on its own timer.
    const saved = saver.save(a);
    pending.shift()!(true);
    await saved;
    expect(saver.onRemote({ v: 1, cards: { coach: { mode: 'hidden' } } })).toBe(false); // noted while waiting
    await advance(5000);
    expect(state.reloads).toBe(1); // the change from elsewhere fetched again
    expect(saver.onRemote(b)).toBe(true);

    // The request never answers: aborted after the timeout, counted as failed, and the stored layout fetched again.
    const stuck = saver.save(b);
    await advance(10_000);
    expect(await stuck).toBe(false);
    expect(aborted.at(-1)!.aborted).toBe(true);
    expect(state.reloads).toBe(2);
    // Not stuck: the next save sends at once.
    void saver.save(c);
    expect(pending.length).toBe(2);
  });

  it("an older save's echo timer doesn't end a newer save's wait, and a finished request's timer is cleared", async () => {
    const { saver, pending, state, advance, timers } = harness();
    // Tap A: answered; its echo wait (5 s) starts. The request's own 10 s timer is gone.
    const first = saver.save(a);
    pending.shift()!(true);
    await first;
    expect(timers.length).toBe(1);
    // 3 s later, tap B then A again, each answered; A's echo is still awaited when the first wait's timer fires.
    await advance(3000);
    const second = saver.save(b);
    pending.shift()!(true);
    await second;
    const third = saver.save(a);
    pending.shift()!(true);
    await third;
    expect(saver.onRemote({ v: 1, cards: { coach: { mode: 'hidden' } } })).toBe(false); // noted while waiting
    await advance(2000); // the first run's timer fires here
    expect(state.reloads).toBe(0);
    expect(saver.beginLoad()()).toBe(false); // still waiting for the newest run's echo
    await advance(3000); // the newest run's own timer
    expect(state.reloads).toBe(1);
    expect(saver.beginLoad()()).toBe(true);
  });

  it('keeps skipping after A, B, A until B and the second A have echoed', async () => {
    const { saver, sent, pending, state } = harness();
    void saver.save(a);
    expect(saver.onRemote(a)).toBe(false); // the first A echoed before its request finished
    void saver.save(b);
    pending.shift()!(true);
    await flush();
    void saver.save(a);
    pending.shift()!(true); // B answered, its echo not here yet
    await flush();
    pending.shift()!(true); // the second A answered
    await flush();
    expect(sent).toEqual([a, b, a]);
    expect(saver.onRemote(b)).toBe(false);
    expect(saver.onRemote(a)).toBe(false);
    expect(saver.onRemote(b)).toBe(true);
    expect(state.reloads).toBe(0);
  });

  it('drops a fetch older than a change applied or a later fetch', () => {
    const { saver } = harness();
    const early = saver.beginLoad();
    expect(saver.onRemote(b)).toBe(true); // arrives while the fetch is on its way
    expect(early()).toBe(false);
    const first = saver.beginLoad();
    const second = saver.beginLoad();
    expect(first()).toBe(false);
    expect(second()).toBe(true);
  });

  it("a fetch already on its way doesn't overwrite a choice made since", async () => {
    const { saver, pending, advance } = harness();
    // A reload is in flight, the lifter taps X, then the old fetch returns: it must not be shown.
    const reload = saver.beginLoad();
    const x = withCardMode(DEFAULT_WORKOUT_SCREEN, 'coach', 'hidden');
    const saving = saver.save(x);
    expect(reload()).toBe(false);
    pending.shift()!(true);
    await saving;
    expect(reload()).toBe(false); // waiting for the echo too
    // So a tap on Y builds on X (what the screen still shows): both cards are in the next save.
    const y = withCardMode(x, 'upNext', 'hidden');
    expect(y.cards).toEqual({ coach: { mode: 'hidden' }, upNext: { mode: 'hidden' } });
    void saver.save(y);
    // A fetch started once everything settled is shown.
    pending.shift()!(true);
    await flush();
    expect(saver.onRemote(y)).toBe(false);
    await advance(0);
    expect(saver.beginLoad()()).toBe(true);
  });
});
