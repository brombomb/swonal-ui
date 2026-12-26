import fs from 'fs';
import { validateProgramCatalog } from './programImport';
import { randomUUID } from 'node:crypto';
import path from 'path';
import type { PrismaClient } from '@prisma/client';
import { guardCatalogRead, openCatalog, programLibraryPath } from './programLibrary';

const BACKUP_PREFIX = 'swonal-backup-';
const MAX_BACKUPS = 7;
const isPrimaryBackup = (name: string) => /^swonal-backup-\d{8}-\d{6}(?:-[a-f0-9]{8})?(?:-primary-only)?\.db$/.test(name);
const catalogSnapshotPath = (primary: string) => primary.replace(/\.db$/, '.program-library.db');

function readableSnapshot(file: string, catalog = false): boolean {
  try {
    const db = openCatalog(file, { readOnly: true });
    try {
      db.exec('PRAGMA trusted_schema=OFF');
      if (db.prepare('PRAGMA integrity_check(1)').get()?.integrity_check !== 'ok') return false;
      if (catalog) validateProgramCatalog(db);
      else {
        for (const table of ['User', 'Exercise', 'WorkoutSession']) {
          db.prepare('SELECT id FROM "' + table + '" LIMIT 1').get();
        }
        if (db.prepare('PRAGMA foreign_key_check').get()) return false;
      }
      return true;
    } finally {
      db.close();
    }
  } catch {
    return false;
  }
}

/** Snapshot the optional catalog independently, including data in its SQLite WAL. */
export function snapshotProgramLibrary(destination: string): boolean {
  const source = programLibraryPath();
  const check = guardCatalogRead(source);
  if (!fs.existsSync(source)) return false;
  const db = openCatalog(source, { readOnly: true });
  try {
    db.exec('PRAGMA trusted_schema=OFF');
    db.prepare('VACUUM INTO ?').run(destination);
    return true;
  } finally {
    db.close();
    check();
  }
}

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
  // New snapshots never overwrite a previous pair if two backups start in the same second.
  const stamp = `${formatUtcStamp()}-${randomUUID().slice(0, 8)}`;
  let targetPath = path.join(backupDir, `${BACKUP_PREFIX}${stamp}.db`);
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

  const catalogPath = catalogSnapshotPath(targetPath);
  const catalogTemp = tmpPath + '.catalog';
  let catalogPublished = false;
  try {
    // A journal, or a catalog replacement during VACUUM, prevents pairing two
    // different revisions. The primary database remains independently recoverable.
    let check: (() => void) | undefined;
    try { check = guardCatalogRead(); } catch { /* primary only */ }
    await prisma.$executeRaw`VACUUM INTO ${tmpPath}`;
    const stat = fs.statSync(tmpPath);
    if (stat.size <= 0) {
      throw new Error('SQLite backup produced an empty file');
    }
    try {
      if (!check) throw new Error('Catalog unavailable');
      const hasCatalog = snapshotProgramLibrary(catalogTemp);
      check();
      if (hasCatalog) {
        fs.renameSync(catalogTemp, catalogPath);
        catalogPublished = true;
      }
    } catch {
      targetPath = targetPath.replace(/\.db$/, '-primary-only.db');
      console.warn('[backup] Program catalog unavailable. Saving primary database only.');
      try { fs.rmSync(catalogTemp, { force: true }); } catch { /* retry cleanup on next backup */ }
    }
    // Publish the primary last so scheduled age checks cannot count an incomplete pair.
    fs.renameSync(tmpPath, targetPath);
  } catch (err) {
    try {
      fs.rmSync(tmpPath, { force: true });
      fs.rmSync(catalogTemp, { force: true });
      if (catalogPublished) fs.rmSync(catalogPath, { force: true });
    } catch {
      // ignore cleanup error
    }
    throw err;
  }

  const entries = fs
    .readdirSync(backupDir)
    .filter(isPrimaryBackup)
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
        fs.rmSync(catalogSnapshotPath(entry.fullPath), { force: true });
      } catch {
        // ignore cleanup error
      }
      return false;
    })
    .sort((a, b) => b.mtimeMs - a.mtimeMs);

  // Keep the latest complete pair even through a prolonged catalog outage.
  const latestPair = entries.find(entry => {
    const catalog = fs.statSync(catalogSnapshotPath(entry.fullPath), { throwIfNoEntry: false });
    return catalog?.isFile() && catalog.size > 0 &&
      readableSnapshot(catalogSnapshotPath(entry.fullPath), true) && readableSnapshot(entry.fullPath);
  });
  for (const stale of entries.slice(MAX_BACKUPS)) {
    // If SQLite inspection is unavailable, retain candidate pairs until
    // a verified replacement exists. Continue rotating primary-only backups.
    if (stale === latestPair || (!latestPair && fs.existsSync(catalogSnapshotPath(stale.fullPath)))) continue;
    try {
      fs.unlinkSync(stale.fullPath);
      fs.rmSync(catalogSnapshotPath(stale.fullPath), { force: true });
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
    if (!isPrimaryBackup(name)) continue;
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
