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

  // An error counts only for a kiosk that has synced before, and only if nothing arrived since.
  if (error && overdue(syncedAtMs) && Date.parse(error.at) > syncedAtMs!) {
    const last = `The last successful sync was ${ago(nowMs - syncedAtMs!)} ago.`;
    warnings.push(
      error.kind === 'refused'
        ? {
            code: 'kiosk_sync_refused',
            message: `The Tonal's sync is being refused because its API token is missing or wrong. ${last} Check the token in the Tonal's sync settings.`,
          }
        : {
            code: 'kiosk_sync_failing',
            message: `Sync from the Tonal is failing. ${last} Error: ${error.message}`,
          }
    );
  } else if (overdue(unsyncedSinceMs)) {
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

/** Health bookkeeping must never fail or delay a sync's outcome. */
async function quietly(what: string, write: () => Promise<unknown>): Promise<void> {
  try {
    await write();
  } catch (err) {
    console.warn(`[Health] Could not record ${what}:`, err);
  }
}

/** The kiosk pulled, so every push of that round was accepted. `at` is when the pull arrived. */
export function recordKioskSynced(at = new Date()): Promise<void> {
  return quietly('the kiosk sync time', async () => {
    await writeSetting(KEY_SYNCED, at.toISOString());
    // ISO strings compare in time order. A set reported after the pull arrived stays unsynced.
    await prisma.appSetting.deleteMany({ where: { key: KEY_UNSYNCED, value: { lte: at.toISOString() } } });
  });
}

export function recordKioskSessionEvent(eventType: string, at = new Date()): Promise<void> {
  if (!SAVED_EVENTS.has(eventType)) return Promise.resolve();
  return quietly('unsynced kiosk activity', () => writeSetting(KEY_UNSYNCED, at.toISOString(), false));
}

function recordSyncError(error: Omit<KioskSyncError, 'at'>, at: Date): Promise<void> {
  return quietly('the sync error', () => writeSetting(KEY_ERROR, JSON.stringify({ at: at.toISOString(), ...error })));
}

export function recordKioskPushFailed(err: unknown, at = new Date()): Promise<void> {
  return recordSyncError({ kind: 'failed', message: describeSyncError(err) }, at);
}

/**
 * For sync requests turned away for a missing or wrong token. These are unauthenticated, so nothing
 * from the request is stored, at most one write a minute is made, and only requests carrying the
 * header the kiosk puts on every sync request count.
 */
export function createRejectionRecorder(): (headers: Record<string, unknown>, at?: Date) => Promise<void> {
  let lastMs = -Infinity;
  return (headers, at = new Date()) => {
    if (headers['x-swonal-program-targets'] !== '1' || at.getTime() - lastMs < REJECTION_INTERVAL_MS) {
      return Promise.resolve();
    }
    lastMs = at.getTime();
    return recordSyncError({ kind: 'refused', message: 'Sync request refused: missing or wrong token.' }, at);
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
