import { ZodError } from 'zod';
import { prisma } from '../db';
import { getDefaultBackupDir, newestBackupAgeMs } from './backupService';

// What GET /api/health tells signed-in callers about data at risk: sets on the Tonal that have not
// reached this server, a sync that is refused or failing, and backups that have stopped. The sync
// state lives in AppSetting rows so it survives restarts.

/** ISO time the kiosk's data last arrived in full: its latest pull, which only follows accepted pushes. */
const KEY_SYNCED = 'health_kiosk_synced_at';
/** ISO time of the first set or workout the kiosk reported since then. */
const KEY_UNSYNCED = 'health_kiosk_unsynced_since';
/** ISO time of the latest one, so a set reported while a pull was being answered is not lost. */
const KEY_LAST_SAVED = 'health_kiosk_last_saved_at';
/** JSON [KioskSyncError] of the latest refused or failed push. */
const KEY_ERROR = 'health_kiosk_sync_error';

export const KIOSK_SYNC_STALE_MS = 2 * 60 * 60 * 1000;
export const BACKUP_STALE_MS = 48 * 60 * 60 * 1000;
/** A server that just started may not have made its due backup yet (see startScheduledBackupLoop). */
export const BACKUP_STARTUP_GRACE_MS = 15 * 60 * 1000;
const REJECTION_INTERVAL_MS = 60 * 1000;
const MAX_ERROR_LENGTH = 200;

/** Kiosk /ws/sync session events that mean something was saved on the Tonal and still has to be pushed. */
const SAVED_EVENTS = new Set(['set_logged', 'workout_completed']);

export interface KioskSyncError {
  at: string;
  kind: 'refused' | 'failed';
  message: string;
  /** For 'failed': the first of the run of failed pushes this one belongs to. */
  since?: string;
}

export interface HealthWarning {
  code: 'kiosk_sync_refused' | 'kiosk_sync_failing' | 'kiosk_sync_stale' | 'backup_stale' | 'backup_missing';
  message: string;
}

export interface HealthSummary {
  lastKioskSyncAt: string | null;
  lastKioskSyncError: KioskSyncError | null;
  kioskUnsyncedSince: string | null;
  lastBackupAt: string | null;
  warnings: HealthWarning[];
}

export interface HealthFacts {
  syncedAtMs: number | null;
  unsyncedSinceMs: number | null;
  error: KioskSyncError | null;
  backupAtMs: number | null;
  nowMs: number;
  serverUpMs: number;
}

function ago(ms: number): string {
  const hours = Math.floor(ms / (60 * 60 * 1000));
  return hours < 48 ? `${hours} hours` : `${Math.floor(hours / 24)} days`;
}

/**
 * The warning rules. A Tonal that is off with nothing left to send, a server no kiosk has synced
 * with, and a fresh install all stay quiet.
 */
export function healthWarnings(facts: HealthFacts): HealthWarning[] {
  const { syncedAtMs, unsyncedSinceMs, error, backupAtMs, nowMs, serverUpMs } = facts;
  const warnings: HealthWarning[] = [];
  const overdue = (ms: number | null) => ms !== null && nowMs - ms >= KIOSK_SYNC_STALE_MS;

  const failing = (message: string, last: string): HealthWarning => ({
    code: 'kiosk_sync_failing',
    message: `Sync from the Tonal is failing. ${last} Error: ${message}`,
  });

  // With an earlier sync, an error counts only if nothing arrived since. Without one, only failed
  // pushes count (anyone on the network can cause a refusal), once they have gone on for two hours.
  if (error && overdue(syncedAtMs) && Date.parse(error.at) > syncedAtMs!) {
    const last = `The last successful sync was ${ago(nowMs - syncedAtMs!)} ago.`;
    warnings.push(
      error.kind === 'refused'
        ? {
            code: 'kiosk_sync_refused',
            message: `The Tonal's sync is being refused because its API token is missing or wrong. ${last} Check the token in the Tonal's sync settings.`,
          }
        : failing(error.message, last)
    );
  } else if (error?.kind === 'failed' && syncedAtMs === null && overdue(Date.parse(error.since ?? error.at))) {
    warnings.push(failing(error.message, 'No sync has succeeded yet.'));
  } else if (overdue(unsyncedSinceMs) && (syncedAtMs === null || unsyncedSinceMs! > syncedAtMs)) {
    warnings.push({
      code: 'kiosk_sync_stale',
      message: `The Tonal saved a workout ${ago(nowMs - unsyncedSinceMs!)} ago that has not synced to this server. Check that the Tonal is on and check its sync status.`,
    });
  }

  if (serverUpMs >= BACKUP_STARTUP_GRACE_MS) {
    if (backupAtMs === null) {
      warnings.push({
        code: 'backup_missing',
        message: 'This server has no backup. Check the server log and the backup folder.',
      });
    } else if (nowMs - backupAtMs >= BACKUP_STALE_MS) {
      warnings.push({
        code: 'backup_stale',
        message: `The newest server backup is ${ago(nowMs - backupAtMs)} old. Check the server log and the backup folder.`,
      });
    }
  }
  return warnings;
}

/** One line, bounded, without the call site Prisma puts in front of the cause. */
export function describeSyncError(err: unknown): string {
  let message: string;
  if (err instanceof ZodError) {
    const issue = err.issues[0];
    message = issue ? `Invalid sync data at ${issue.path.join('.') || '(root)'}: ${issue.message}` : 'Invalid sync data';
  } else if (err instanceof Error) {
    const lines = (err.message || err.name).split('\n').map((l) => l.trim()).filter(Boolean);
    message = lines[lines.length - 1] ?? err.name;
    const code = (err as { code?: unknown }).code;
    if (typeof code === 'string' && /^P\d{4}$/.test(code)) message = `Database error ${code}: ${message}`;
  } else {
    message = String(err);
  }
  message = message.replace(/\s+/g, ' ').trim() || 'Unknown error';
  return message.length > MAX_ERROR_LENGTH ? `${message.slice(0, MAX_ERROR_LENGTH - 3)}...` : message;
}

async function writeSetting(key: string, value: string, overwrite = true): Promise<void> {
  await prisma.appSetting.upsert({ where: { key }, create: { key, value }, update: overwrite ? { value } : {} });
}

let writes = Promise.resolve();

/**
 * Health bookkeeping must never fail a sync. Writes run one at a time, in the order they were asked
 * for, so a set reported just before a pull can't be written after the pull has cleared it.
 */
function quietly(what: string, write: () => Promise<unknown>): Promise<void> {
  writes = writes.then(async () => {
    try {
      await write();
    } catch (err) {
      console.warn(`[Health] Could not record ${what}:`, err);
    }
  });
  return writes;
}

function upsertSetting(key: string, value: string, overwrite = true) {
  return prisma.appSetting.upsert({ where: { key }, create: { key, value }, update: overwrite ? { value } : {} });
}

async function readSetting(key: string): Promise<string | undefined> {
  return (await prisma.appSetting.findUnique({ where: { key } }))?.value;
}

/** Sync requests from the kiosk carry this header. Others say nothing about the Tonal. */
function isKioskSync(headers: Record<string, unknown>): boolean {
  return headers['x-swonal-program-targets'] === '1';
}

/** A pull was answered, so every push of that round was accepted. `at` is when the pull arrived. */
export function recordKioskSynced(at = new Date()): Promise<void> {
  return quietly('the kiosk sync time', async () => {
    // ISO strings compare in time order. A set reported after the pull arrived stays unsynced.
    const arrived = at.toISOString();
    const lastSaved = await readSetting(KEY_LAST_SAVED);
    await prisma.$transaction([
      upsertSetting(KEY_SYNCED, arrived),
      prisma.appSetting.deleteMany({ where: { key: KEY_UNSYNCED, value: { lte: arrived } } }),
      ...(lastSaved && lastSaved > arrived ? [upsertSetting(KEY_UNSYNCED, lastSaved, false)] : []),
    ]);
  });
}

export function recordKioskSessionEvent(eventType: string, at = new Date()): Promise<void> {
  if (!SAVED_EVENTS.has(eventType)) return Promise.resolve();
  const iso = at.toISOString();
  return quietly('unsynced kiosk activity', () =>
    prisma.$transaction([upsertSetting(KEY_UNSYNCED, iso, false), upsertSetting(KEY_LAST_SAVED, iso)])
  );
}

export function recordKioskPushFailed(headers: Record<string, unknown>, err: unknown, at = new Date()): Promise<void> {
  if (!isKioskSync(headers)) return Promise.resolve();
  return quietly('the sync error', async () => {
    const previous = parseSyncError(await readSetting(KEY_ERROR));
    const since = previous?.kind === 'failed' ? (previous.since ?? previous.at) : at.toISOString();
    const error: KioskSyncError = { at: at.toISOString(), kind: 'failed', message: describeSyncError(err), since };
    await upsertSetting(KEY_ERROR, JSON.stringify(error));
  });
}

/**
 * For sync requests turned away for a missing or wrong token. These are unauthenticated, so nothing
 * from the request is stored, at most one write a minute is made, and only requests carrying the
 * header the kiosk puts on every sync request count.
 */
export function createRejectionRecorder(): (headers: Record<string, unknown>, at?: Date) => Promise<void> {
  let lastMs = -Infinity;
  return (headers, at = new Date()) => {
    if (!isKioskSync(headers) || at.getTime() - lastMs < REJECTION_INTERVAL_MS) {
      return Promise.resolve();
    }
    lastMs = at.getTime();
    const error: KioskSyncError = {
      at: at.toISOString(),
      kind: 'refused',
      message: 'Sync request refused: missing or wrong token.',
    };
    return quietly('the sync error', () => upsertSetting(KEY_ERROR, JSON.stringify(error)));
  };
}

function toMs(raw: string | undefined): number | null {
  const ms = raw ? Date.parse(raw) : NaN;
  return Number.isFinite(ms) ? ms : null;
}

function parseSyncError(raw: string | undefined): KioskSyncError | null {
  try {
    const value = JSON.parse(raw ?? 'null') as KioskSyncError | null;
    return value && typeof value.at === 'string' && typeof value.message === 'string' ? value : null;
  } catch {
    return null;
  }
}

export async function buildHealthSummary(
  options: { backupDir?: string; nowMs?: number; serverUpMs?: number } = {}
): Promise<HealthSummary> {
  const nowMs = options.nowMs ?? Date.now();
  const rows = await prisma.appSetting.findMany({ where: { key: { in: [KEY_SYNCED, KEY_UNSYNCED, KEY_ERROR] } } });
  const stored = new Map(rows.map((row) => [row.key, row.value]));
  const age = newestBackupAgeMs(options.backupDir ?? getDefaultBackupDir(), nowMs);
  const facts: HealthFacts = {
    syncedAtMs: toMs(stored.get(KEY_SYNCED)),
    unsyncedSinceMs: toMs(stored.get(KEY_UNSYNCED)),
    error: parseSyncError(stored.get(KEY_ERROR)),
    backupAtMs: age === null ? null : nowMs - age,
    nowMs,
    serverUpMs: options.serverUpMs ?? process.uptime() * 1000,
  };
  const iso = (ms: number | null) => (ms === null ? null : new Date(ms).toISOString());
  return {
    lastKioskSyncAt: iso(facts.syncedAtMs),
    lastKioskSyncError: facts.error,
    kioskUnsyncedSince: iso(facts.unsyncedSinceMs),
    lastBackupAt: iso(facts.backupAtMs),
    warnings: healthWarnings(facts),
  };
}
