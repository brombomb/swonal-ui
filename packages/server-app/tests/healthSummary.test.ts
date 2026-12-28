import fs from 'fs';
import os from 'os';
import path from 'path';
import WebSocket from 'ws';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { prisma } from '../src/server/db';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';
import {
  createRejectionRecorder,
  describeSyncError,
  healthWarnings,
  HealthFacts,
  recordKioskSessionEvent,
  recordKioskSynced,
} from '../src/server/services/healthService';
import { parseHealthWarnings } from '../src/client/src/utils/health';

const HOUR = 60 * 60 * 1000;
const DAY = 24 * HOUR;
const NOW = Date.UTC(2026, 0, 20, 12);
const TOKEN = 'health-test-token';
const PUBLIC_FIELDS = ['daemonConnected', 'programTargetsSync', 'serverMode', 'status', 'syncProtocolVersion', 'timestamp'];
const KEYS = { startsWith: 'health_' };

/** A healthy server a kiosk synced with a minute ago. */
const healthy: HealthFacts = {
  syncedAtMs: NOW - 60_000,
  unsyncedSinceMs: null,
  error: null,
  backupAtMs: NOW - HOUR,
  nowMs: NOW,
  serverUpMs: DAY,
};
const codes = (facts: Partial<HealthFacts>) => healthWarnings({ ...healthy, ...facts }).map((w) => w.code);
const errorAt = (ms: number, kind: 'refused' | 'failed' = 'refused') => ({
  at: new Date(ms).toISOString(),
  kind,
  message: 'boom',
});

describe('health warning rules', () => {
  it('stays quiet on a healthy server', () => {
    expect(codes({})).toEqual([]);
  });

  it('stays quiet on a fresh install, and on a server no kiosk has synced with', () => {
    // Just started: no backup yet, which the startup check is about to make.
    expect(codes({ syncedAtMs: null, backupAtMs: null, serverUpMs: 30_000 })).toEqual([]);
    // Refused requests alone (anyone on the network can make them) raise nothing.
    expect(codes({ syncedAtMs: null, error: errorAt(NOW - 5 * HOUR) })).toEqual([]);
    expect(codes({ syncedAtMs: null })).toEqual([]);
  });

  it('stays quiet for a Tonal that was off for a week with nothing left to send', () => {
    expect(codes({ syncedAtMs: NOW - 7 * DAY })).toEqual([]);
    // Also with an older error that a later sync got past.
    expect(codes({ syncedAtMs: NOW - 7 * DAY, error: errorAt(NOW - 8 * DAY, 'failed') })).toEqual([]);
  });

  it('warns when saved sets have not arrived for two hours, synced before or not', () => {
    expect(codes({ syncedAtMs: NOW - 4 * HOUR, unsyncedSinceMs: NOW - HOUR })).toEqual([]);
    expect(codes({ syncedAtMs: NOW - 4 * HOUR, unsyncedSinceMs: NOW - 3 * HOUR })).toEqual(['kiosk_sync_stale']);
    expect(codes({ syncedAtMs: null, unsyncedSinceMs: NOW - 3 * HOUR })).toEqual(['kiosk_sync_stale']);
    const [warning] = healthWarnings({ ...healthy, syncedAtMs: NOW - 30 * HOUR, unsyncedSinceMs: NOW - 29 * HOUR });
    expect(warning.message).toBe(
      'The Tonal saved a workout 29 hours ago that has not synced to this server. Check that the Tonal is on and check its sync status.'
    );
  });

  it('never says sets are missing when a sync came after them', () => {
    expect(codes({ syncedAtMs: NOW - HOUR, unsyncedSinceMs: NOW - 3 * HOUR })).toEqual([]);
    expect(codes({ syncedAtMs: NOW - 3 * HOUR, unsyncedSinceMs: NOW - 3 * HOUR })).toEqual([]);
  });

  it('warns about a kiosk whose first pushes have kept failing for two hours', () => {
    const since = (ms: number) => ({ ...errorAt(NOW - 60_000, 'failed'), since: new Date(ms).toISOString() });
    expect(codes({ syncedAtMs: null, error: since(NOW - HOUR) })).toEqual([]);
    expect(codes({ syncedAtMs: null, error: errorAt(NOW - 3 * HOUR, 'failed') })).toEqual(['kiosk_sync_failing']);
    // It names the error rather than the sets that are waiting.
    const [warning, ...rest] = healthWarnings({
      ...healthy,
      syncedAtMs: null,
      unsyncedSinceMs: NOW - 3 * HOUR,
      error: since(NOW - 3 * HOUR),
    });
    expect(rest).toEqual([]);
    expect(warning.message).toBe('Sync from the Tonal is failing. No sync has succeeded yet. Error: boom');
  });

  it('warns that a sync is refused for its token, once nothing has arrived for two hours', () => {
    const refused = { syncedAtMs: NOW - 29 * HOUR, error: errorAt(NOW - 60_000) };
    expect(healthWarnings({ ...healthy, ...refused })).toEqual([
      {
        code: 'kiosk_sync_refused',
        message:
          "The Tonal's sync is being refused because its API token is missing or wrong. The last successful sync was 29 hours ago. Check the token in the Tonal's sync settings.",
      },
    ]);
    expect(codes({ syncedAtMs: NOW - HOUR, error: errorAt(NOW - 60_000) })).toEqual([]);
  });

  it('warns that sync is failing, with the error, and only once', () => {
    const failing = { syncedAtMs: NOW - 3 * DAY, unsyncedSinceMs: NOW - DAY, error: errorAt(NOW - 60_000, 'failed') };
    expect(codes(failing)).toEqual(['kiosk_sync_failing']);
    expect(healthWarnings({ ...healthy, ...failing })[0].message).toBe(
      'Sync from the Tonal is failing. The last successful sync was 3 days ago. Error: boom'
    );
  });

  it('warns about a missing or old backup, after the startup grace', () => {
    expect(codes({ backupAtMs: null })).toEqual(['backup_missing']);
    expect(codes({ backupAtMs: NOW - 47 * HOUR })).toEqual([]);
    expect(codes({ backupAtMs: NOW - 3 * DAY })).toEqual(['backup_stale']);
    // A server that was off for a week backs up a minute after it starts.
    expect(codes({ backupAtMs: NOW - 7 * DAY, serverUpMs: 60_000 })).toEqual([]);
  });

  it('describes an error in one bounded line, keeping a database code and cause', () => {
    const prismaError = Object.assign(
      new Error('Invalid `tx.setLog.create()` invocation in\n/srv/app/sync.js:398\n\n  395 code\nForeign key constraint failed'),
      { code: 'P2003' }
    );
    expect(describeSyncError(prismaError)).toBe('Database error P2003: Foreign key constraint failed');
    expect(describeSyncError(new Error('x'.repeat(500)))).toHaveLength(200);
  });

  it('the banner ignores missing or malformed warnings', () => {
    for (const body of [null, {}, { warnings: 'no' }, { warnings: [null, 1, { code: 'x' }] }]) {
      expect(parseHealthWarnings(body)).toEqual([]);
    }
    expect(parseHealthWarnings({ warnings: [{ code: 'a', message: 'b' }] })).toEqual([{ code: 'a', message: 'b' }]);
  });
});

describe('health summary on a running server', () => {
  let srv: SwonalServerHandle;
  let dir: string;
  let base: string;
  const saved = Object.fromEntries(
    ['SWONAL_API_TOKEN', 'SWONAL_AUTH_PASSCODE', 'SWONAL_BACKUP_DIR', 'SWONAL_SETTINGS_FILE'].map((k) => [k, process.env[k]])
  );
  // Marks a request as coming from the network rather than this machine.
  const lan = { 'x-forwarded-for': '192.168.0.50' };
  const signedIn = { ...lan, authorization: `Bearer ${TOKEN}` };
  const kiosk = { ...signedIn, 'x-swonal-program-targets': '1' };
  const badKiosk = { ...lan, 'x-swonal-program-targets': '1' };

  const health = async (headers: Record<string, string> = signedIn) =>
    (await (await fetch(`${base}/api/health`, { headers })).json()) as Record<string, any>;
  const stored = async (key: string) => (await prisma.appSetting.findUnique({ where: { key } }))?.value ?? null;
  const pull = () => fetch(`${base}/api/sync/pull?since=1`, { headers: kiosk });
  const push = (body: unknown, headers = kiosk) =>
    fetch(`${base}/api/sync/push`, {
      method: 'POST',
      headers: { ...headers, 'content-type': 'application/json' },
      body: JSON.stringify(body),
    });
  const backdate = (key: string, ageMs: number) =>
    prisma.appSetting.update({ where: { key }, data: { value: new Date(Date.now() - ageMs).toISOString() } });

  beforeAll(async () => {
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-health-'));
    process.env.SWONAL_SETTINGS_FILE = path.join(dir, 'settings.json');
    process.env.SWONAL_BACKUP_DIR = path.join(dir, 'backups');
    process.env.SWONAL_API_TOKEN = TOKEN;
    delete process.env.SWONAL_AUTH_PASSCODE;
    invalidateRuntimeSettingsCache();
  });

  beforeEach(async () => {
    await prisma.appSetting.deleteMany({ where: { key: KEYS } });
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    base = `http://127.0.0.1:${(srv.server.address() as { port: number }).port}`;
  });

  afterEach(async () => {
    vi.restoreAllMocks();
    await srv.close();
  });

  afterAll(() => {
    for (const [key, value] of Object.entries(saved)) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
    invalidateRuntimeSettingsCache();
    fs.rmSync(dir, { recursive: true, force: true });
  });

  it.each([undefined, '4321'])('tells an anonymous network caller nothing new (passcode %s)', async (passcode) => {
    if (passcode) process.env.SWONAL_AUTH_PASSCODE = passcode;
    try {
      const status = await (await fetch(`${base}/api/auth/status`, { headers: lan })).json();
      expect(status).toMatchObject({ enabled: Boolean(passcode), authenticated: false });
      vi.spyOn(process, 'uptime').mockReturnValue(3600);
      await recordKioskSynced(new Date(Date.now() - DAY));
      await recordKioskSessionEvent('set_logged', new Date(Date.now() - 5 * HOUR));
      expect(Object.keys(await health(lan)).sort()).toEqual(PUBLIC_FIELDS);
      expect(Object.keys(await health({ ...lan, authorization: 'Bearer wrong' })).sort()).toEqual(PUBLIC_FIELDS);
      const full = await health();
      expect(full.status).toBe('ok');
      expect(full.warnings.map((w: { code: string }) => w.code)).toEqual(['kiosk_sync_stale', 'backup_missing']);
    } finally {
      delete process.env.SWONAL_AUTH_PASSCODE;
    }
  });

  it('records when the kiosk data arrived, and clears the unsynced mark', async () => {
    expect(await health()).toMatchObject({ lastKioskSyncAt: null, kioskUnsyncedSince: null, warnings: [] });
    await recordKioskSessionEvent('rest_started');
    expect((await health()).kioskUnsyncedSince).toBeNull();
    await recordKioskSessionEvent('set_logged', new Date(Date.now() - 3 * HOUR));
    await recordKioskSessionEvent('workout_completed'); // The first time is the one kept.
    const unsynced = (await health()).kioskUnsyncedSince;
    expect(Date.now() - Date.parse(unsynced)).toBeGreaterThan(2 * HOUR);

    expect((await pull()).status).toBe(200);
    const after = await health();
    expect(after.kioskUnsyncedSince).toBeNull();
    expect(Date.now() - Date.parse(after.lastKioskSyncAt)).toBeLessThan(60_000);
  });

  it('keeps a set reported after the pull arrived', async () => {
    await recordKioskSessionEvent('set_logged');
    await recordKioskSynced(new Date(Date.now() - 1000));
    expect((await health()).kioskUnsyncedSince).not.toBeNull();
  });

  it('keeps a set reported while a pull is answered, when an older one was waiting', async () => {
    await recordKioskSessionEvent('set_logged', new Date(Date.now() - 3 * HOUR));
    const transaction = prisma.$transaction.bind(prisma);
    let during = 0;
    vi.spyOn(prisma, '$transaction').mockImplementationOnce((async (arg: any) => {
      await new Promise((resolve) => setTimeout(resolve, 20));
      during = Date.now();
      await recordKioskSessionEvent('set_logged', new Date(during));
      return transaction(arg);
    }) as any);
    expect((await pull()).status).toBe(200);
    expect(await stored('health_kiosk_unsynced_since')).toBe(new Date(during).toISOString());
    expect(Date.parse((await stored('health_kiosk_synced_at'))!)).toBeLessThan(during);
  });

  it('writes a set reported just before a pull before the pull clears it', async () => {
    const transaction = prisma.$transaction.bind(prisma);
    vi.spyOn(prisma, '$transaction').mockImplementationOnce((async (arg: any) => {
      await new Promise((resolve) => setTimeout(resolve, 100));
      return transaction(arg);
    }) as any);
    const reported = recordKioskSessionEvent('set_logged');
    const synced = recordKioskSynced(new Date(Date.now() + 5));
    await Promise.all([reported, synced]);
    expect(await stored('health_kiosk_unsynced_since')).toBeNull();
  });

  it('keeps the old sync time when the mark cannot be cleared with it', async () => {
    await recordKioskSynced(new Date(NOW));
    await recordKioskSessionEvent('set_logged', new Date(NOW + HOUR));
    await prisma.$executeRawUnsafe(
      `CREATE TRIGGER health_keep_mark BEFORE DELETE ON "AppSetting" WHEN old.key = 'health_kiosk_unsynced_since'
       BEGIN SELECT RAISE(ABORT, 'kept'); END`
    );
    try {
      vi.spyOn(console, 'warn').mockImplementation(() => {});
      await recordKioskSynced(new Date(NOW + 2 * HOUR));
      expect(await stored('health_kiosk_synced_at')).toBe(new Date(NOW).toISOString());
    } finally {
      await prisma.$executeRawUnsafe('DROP TRIGGER health_keep_mark');
    }
  });

  it('does not count a pull that failed as a sync', async () => {
    vi.spyOn(prisma, '$transaction').mockRejectedValueOnce(new Error('database is locked'));
    expect((await pull()).status).toBe(500);
    expect(await stored('health_kiosk_synced_at')).toBeNull();
  });

  it('remembers when a run of failed pushes began', async () => {
    await push({ users: 'nope' });
    await vi.waitFor(async () => expect(await stored('health_kiosk_sync_error')).not.toBeNull());
    const first = JSON.parse((await stored('health_kiosk_sync_error'))!);
    await new Promise((resolve) => setTimeout(resolve, 20));
    await push({ users: 'nope' });
    const second = JSON.parse((await stored('health_kiosk_sync_error'))!);
    expect(second.since).toBe(first.at);
    expect(second.at > first.at).toBe(true);
  });

  it.each([
    ['not JSON', '{"users": ', 400, 'The upload could not be read.'],
    ['too large', JSON.stringify({ x: 'a'.repeat(3 * 1024 * 1024) }), 413, 'The upload is too large for this server.'],
  ])('records a push that is %s', async (_name, body, status, message) => {
    const send = (headers: Record<string, string>) =>
      fetch(`${base}/api/sync/push`, { method: 'POST', headers: { ...headers, 'content-type': 'application/json' }, body });
    // Not from a signed-in kiosk: nothing is stored.
    expect((await send(badKiosk)).status).toBe(status);
    expect((await send(signedIn)).status).toBe(status);
    await new Promise((resolve) => setTimeout(resolve, 200));
    expect(await stored('health_kiosk_sync_error')).toBeNull();
    expect((await send(kiosk)).status).toBe(status);
    await vi.waitFor(async () => expect((await health()).lastKioskSyncError?.message).toBe(message));
  });

  it('ignores a failed push that is not from a kiosk', async () => {
    expect((await push({ users: 'nope' }, signedIn as typeof kiosk)).status).toBe(400);
    expect(await stored('health_kiosk_sync_error')).toBeNull();
  });

  it('counts a set the kiosk reports over /ws/sync', async () => {
    const ws = new WebSocket(`${base.replace('http', 'ws')}/ws/sync`, { headers: kiosk });
    await new Promise((resolve) => ws.once('message', resolve));
    ws.send(JSON.stringify({ type: 'session_event', eventType: 'set_logged', payload: {} }));
    await vi.waitFor(async () => expect(await stored('health_kiosk_unsynced_since')).not.toBeNull());
    ws.close();
  });

  it('records a rejected push, and warns once the last sync is old', async () => {
    await pull();
    expect((await push({ users: 'nope' })).status).toBe(400);
    await vi.waitFor(async () => expect((await health()).lastKioskSyncError?.kind).toBe('failed'));
    await backdate('health_kiosk_synced_at', 3 * HOUR);
    const full = await health();
    expect(full.warnings.map((w: { code: string }) => w.code)).toEqual(['kiosk_sync_failing']);
    expect(full.warnings[0].message).toContain('Invalid sync data at users');
  });

  it.each(['push', 'ws'])('records a kiosk %s refused for its token', async (channel) => {
    await pull();
    await backdate('health_kiosk_synced_at', 29 * HOUR);
    if (channel === 'push') {
      expect((await push({}, badKiosk)).status).toBe(401);
    } else {
      const ws = new WebSocket(`${base.replace('http', 'ws')}/ws/sync`, { headers: badKiosk });
      await new Promise((resolve) => ws.once('close', resolve));
    }
    await vi.waitFor(async () =>
      expect((await health()).warnings.map((w: { code: string }) => w.code)).toEqual(['kiosk_sync_refused'])
    );
  });

  it('ignores refused requests that are not a kiosk sync', async () => {
    await pull();
    expect((await push({}, lan as typeof kiosk)).status).toBe(401);
    expect((await fetch(`${base}/api/users`, { headers: badKiosk })).status).toBe(401);
    await new Promise((resolve) => setTimeout(resolve, 200));
    expect(await stored('health_kiosk_sync_error')).toBeNull();
  });

  it('writes at most one refusal a minute and stores nothing from the request', async () => {
    const record = createRejectionRecorder();
    const headers = { 'x-swonal-program-targets': '1', authorization: 'Bearer secret-guess' };
    await record(headers, new Date(NOW));
    await record(headers, new Date(NOW + 30_000));
    expect(await stored('health_kiosk_sync_error')).toContain(new Date(NOW).toISOString());
    await record(headers, new Date(NOW + 61_000));
    const value = await stored('health_kiosk_sync_error');
    expect(value).toContain(new Date(NOW + 61_000).toISOString());
    expect(value).not.toContain('secret-guess');
  });

  it('reports the newest backup', async () => {
    fs.mkdirSync(process.env.SWONAL_BACKUP_DIR!, { recursive: true });
    const file = path.join(process.env.SWONAL_BACKUP_DIR!, 'swonal-backup-20260101-000000.db');
    fs.writeFileSync(file, 'data');
    fs.utimesSync(file, (Date.now() - 3 * DAY) / 1000, (Date.now() - 3 * DAY) / 1000);
    vi.spyOn(process, 'uptime').mockReturnValue(3600);
    const full = await health();
    expect(Date.now() - Date.parse(full.lastBackupAt)).toBeGreaterThan(2 * DAY);
    expect(full.warnings.map((w: { code: string }) => w.code)).toEqual(['backup_stale']);
    fs.rmSync(file);
  });
});
