import fs from 'fs';
import path from 'path';
import type { PrismaClient } from '@prisma/client';

const BACKUP_PREFIX = 'swonal-backup-';
const MAX_BACKUPS = 7;

export function getDefaultBackupDir(): string {
  const custom = process.env.SWONAL_BACKUP_DIR?.trim();
  if (custom) return path.resolve(custom);
  const dbUrl = process.env.DATABASE_URL?.trim();
  if (dbUrl?.startsWith('file:')) {
    const rawPath = dbUrl.slice('file:'.length).split('?')[0];
    if (rawPath && rawPath !== ':memory:') {
      const resolvedDb = path.isAbsolute(rawPath)
        ? rawPath
        : path.resolve(process.cwd(), 'prisma', rawPath);
      return path.join(path.dirname(resolvedDb), 'backups');
    }
  }
  if (fs.existsSync('/data')) {
    return '/data/backups';
  }
  return path.resolve(__dirname, '../../../prisma/data/backups');
}

function formatUtcStamp(date = new Date()): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  return [
    date.getUTCFullYear(),
    pad(date.getUTCMonth() + 1),
    pad(date.getUTCDate()),
    '-',
    pad(date.getUTCHours()),
    pad(date.getUTCMinutes()),
    pad(date.getUTCSeconds()),
  ].join('');
}

export async function createRotatingSqliteBackup(
  prisma: PrismaClient,
  backupDir = getDefaultBackupDir()
): Promise<string> {
  fs.mkdirSync(backupDir, { recursive: true });
  const stamp = formatUtcStamp();
  const targetPath = path.join(backupDir, `${BACKUP_PREFIX}${stamp}.db`);
  const tmpPath = path.join(
    backupDir,
    `${BACKUP_PREFIX}${stamp}.tmp.${process.pid}.${Date.now()}`
  );

  // Clean up any orphaned temporary files left by prior interrupted backups.
  for (const name of fs.readdirSync(backupDir)) {
    if (name.startsWith(BACKUP_PREFIX) && name.includes('.tmp.')) {
      try {
        fs.unlinkSync(path.join(backupDir, name));
      } catch {
        // ignore cleanup error
      }
    }
  }

  try {
    await prisma.$executeRaw`VACUUM INTO ${tmpPath}`;
    const stat = fs.statSync(tmpPath);
    if (stat.size <= 0) {
      throw new Error('SQLite backup produced an empty file');
    }
    fs.renameSync(tmpPath, targetPath);
  } catch (err) {
    try {
      if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
    } catch {
      // ignore cleanup error
    }
    throw err;
  }

  const entries = fs
    .readdirSync(backupDir)
    .filter((f) => f.startsWith(BACKUP_PREFIX) && f.endsWith('.db'))
    .map((name) => {
      const fullPath = path.join(backupDir, name);
      const stat = fs.statSync(fullPath);
      return { fullPath, mtimeMs: stat.mtimeMs, size: stat.size };
    })
    .filter((entry) => {
      if (entry.size > 0) return true;
      // Remove corrupted/0-byte snapshots without letting them count toward retention.
      try {
        fs.unlinkSync(entry.fullPath);
      } catch {
        // ignore cleanup error
      }
      return false;
    })
    .sort((a, b) => b.mtimeMs - a.mtimeMs);

  for (const stale of entries.slice(MAX_BACKUPS)) {
    try {
      fs.unlinkSync(stale.fullPath);
    } catch {
      // ignore cleanup error
    }
  }
  return targetPath;
}

const DAY_MS = 24 * 60 * 60 * 1000;
const FUTURE_SKEW_MS = 60 * 1000;

/**
 * Age in ms of the newest complete rotating backup in `backupDir`, or null when there is none.
 * Backups stamped more than a minute in the future (the clock moved back) are ignored, so they
 * neither stop backups nor make every check due: with only such files the result is null (due), and
 * once a backup at the current time exists, its age counts. Smaller skew (sub-ms file times) counts
 * as fresh.
 */
export function newestBackupAgeMs(backupDir: string, nowMs = Date.now()): number | null {
  let names: string[];
  try {
    names = fs.readdirSync(backupDir);
  } catch {
    return null;
  }
  let newest: number | null = null;
  for (const name of names) {
    if (!name.startsWith(BACKUP_PREFIX) || !name.endsWith('.db')) continue;
    try {
      const stat = fs.statSync(path.join(backupDir, name));
      if (stat.size <= 0) continue;
      if (stat.mtimeMs > nowMs + FUTURE_SKEW_MS) continue; // clock moved back: not usable
      if (newest === null || stat.mtimeMs > newest) newest = stat.mtimeMs;
    } catch {
      // ignore files removed while scanning
    }
  }
  if (newest === null) return null;
  return Math.max(0, nowMs - newest);
}

/** Makes a rotating backup when the newest one is older than `maxAgeMs` (or missing). */
export async function runBackupIfDue(
  prisma: PrismaClient,
  options: { backupDir?: string; nowMs?: number; maxAgeMs?: number } = {}
): Promise<string | null> {
  const backupDir = options.backupDir ?? getDefaultBackupDir();
  const age = newestBackupAgeMs(backupDir, options.nowMs ?? Date.now());
  if (age !== null && age < (options.maxAgeMs ?? DAY_MS)) return null;
  return createRotatingSqliteBackup(prisma, backupDir);
}

export interface BackupLoopOptions {
  /** First check after start-up; 0 runs it on the next tick. */
  startupDelayMs?: number;
  /** How often to check whether a backup is due. */
  checkIntervalMs?: number;
  /** Test hook: replaces the due-check + backup. */
  run?: () => Promise<unknown>;
  /** Test hook: run even when NODE_ENV is test. */
  ignoreTestEnv?: boolean;
}

/**
 * Daily rotating backups that survive restarts. A plain 24 h interval from process start never
 * fires on a server that restarts more often than daily (updates, reboots), so instead this checks
 * shortly after start-up and then hourly, and backs up whenever the newest backup is over 24 h old.
 */
export function startScheduledBackupLoop(
  prisma: PrismaClient,
  options: BackupLoopOptions = {}
): () => void {
  if (
    !options.ignoreTestEnv &&
    (process.env.SWONAL_SKIP_DOTENV === '1' || process.env.NODE_ENV === 'test')
  ) {
    return () => {};
  }

  const run = options.run ?? (() => runBackupIfDue(prisma));
  let inFlight = false;
  const tick = () => {
    if (inFlight) return;
    inFlight = true;
    void run()
      .catch((err) => {
        console.warn('[BackupService] Scheduled rotating backup failed:', err);
      })
      .finally(() => {
        inFlight = false;
      });
  };

  const startup = setTimeout(tick, options.startupDelayMs ?? 60 * 1000);
  startup.unref();
  const timer = setInterval(tick, options.checkIntervalMs ?? 60 * 60 * 1000);
  timer.unref();
  return () => {
    clearTimeout(startup);
    clearInterval(timer);
  };
}
