import fs from 'fs';
import os from 'os';
import path from 'path';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { prisma } from '../src/server/db';
import {
  newestBackupAgeMs,
  runBackupIfDue,
  startScheduledBackupLoop,
} from '../src/server/services/backupService';

const HOUR = 60 * 60 * 1000;
const DAY = 24 * HOUR;

function writeBackup(dir: string, name: string, mtimeMs: number, size = 8192): void {
  const p = path.join(dir, name);
  fs.writeFileSync(p, Buffer.alloc(size, 1));
  fs.utimesSync(p, mtimeMs / 1000, mtimeMs / 1000);
}

describe('Scheduled backups survive restarts', () => {
  let dir: string;

  beforeAll(() => {
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-backup-sched-'));
  });

  afterEach(() => {
    vi.useRealTimers();
    for (const f of fs.readdirSync(dir)) fs.rmSync(path.join(dir, f), { force: true });
  });

  afterAll(async () => {
    fs.rmSync(dir, { recursive: true, force: true });
    await prisma.$disconnect();
  });

  it('reports the newest complete backup age and ignores temp and empty files', () => {
    const now = Date.now();
    expect(newestBackupAgeMs(path.join(dir, 'missing'), now)).toBeNull();
    expect(newestBackupAgeMs(dir, now)).toBeNull();
    writeBackup(dir, 'swonal-backup-20260101-000000.db', now - 3 * DAY);
    writeBackup(dir, 'swonal-backup-20260102-000000.db', now - 2 * HOUR);
    writeBackup(dir, 'swonal-backup-20260103-000000.db', now - HOUR, 0);
    writeBackup(dir, 'swonal-backup-20260103-000000.tmp.1.2', now - 60_000);
    writeBackup(dir, 'other.db', now - 60_000);
    const age = newestBackupAgeMs(dir, now)!;
    expect(age).toBeGreaterThanOrEqual(2 * HOUR - 2000);
    expect(age).toBeLessThanOrEqual(2 * HOUR + 2000);
  });

  it('ignores backups stamped well in the future (clock moved back); small skew counts as fresh', () => {
    const now = Date.now();
    writeBackup(dir, 'swonal-backup-20990101-000000.db', now + 5 * DAY);
    expect(newestBackupAgeMs(dir, now)).toBeNull(); // only future-dated files: due
    writeBackup(dir, 'swonal-backup-20261130-000000.db', now - 2 * HOUR);
    const age = newestBackupAgeMs(dir, now)!; // the current-time backup counts, not the future one
    expect(age).toBeGreaterThanOrEqual(2 * HOUR - 2000);
    expect(age).toBeLessThanOrEqual(2 * HOUR + 2000);
    fs.rmSync(path.join(dir, 'swonal-backup-20261130-000000.db'));
    writeBackup(dir, 'swonal-backup-20261130-000001.db', now + 500);
    expect(newestBackupAgeMs(dir, now)).toBe(0);
  });

  it('a future-dated backup does not make every hourly check back up again', async () => {
    const now = Date.now();
    writeBackup(dir, 'swonal-backup-20990101-000000.db', now + 5 * DAY);
    const first = await runBackupIfDue(prisma, { backupDir: dir });
    expect(first).not.toBeNull(); // nothing usable yet: due
    expect(await runBackupIfDue(prisma, { backupDir: dir, nowMs: Date.now() + HOUR })).toBeNull();
  });

  it('backs up only when the newest backup is over a day old or missing', async () => {
    const first = await runBackupIfDue(prisma, { backupDir: dir });
    expect(first).not.toBeNull();
    expect(fs.existsSync(first!)).toBe(true);

    expect(await runBackupIfDue(prisma, { backupDir: dir })).toBeNull();

    const later = Date.now() + DAY + HOUR;
    const second = await runBackupIfDue(prisma, { backupDir: dir, nowMs: later });
    expect(second).not.toBeNull();
  });

  it('checks soon after start-up and hourly, not only 24 h after start', async () => {
    vi.useFakeTimers();
    const run = vi.fn(() => Promise.resolve(null));
    const stop = startScheduledBackupLoop(prisma, {
      run,
      ignoreTestEnv: true,
      startupDelayMs: 60_000,
      checkIntervalMs: HOUR,
    });

    await vi.advanceTimersByTimeAsync(59_000);
    expect(run).toHaveBeenCalledTimes(0);
    await vi.advanceTimersByTimeAsync(1_000);
    expect(run).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(HOUR);
    expect(run).toHaveBeenCalledTimes(2);

    stop();
    await vi.advanceTimersByTimeAsync(3 * HOUR);
    expect(run).toHaveBeenCalledTimes(2);
  });

  it('never runs two backups at once and keeps going after a failure', async () => {
    vi.useFakeTimers();
    let release: () => void = () => {};
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const run = vi
      .fn<() => Promise<unknown>>()
      .mockImplementationOnce(() => new Promise<void>((r) => (release = r)))
      .mockImplementationOnce(() => Promise.reject(new Error('disk full')))
      .mockImplementation(() => Promise.resolve(null));
    const stop = startScheduledBackupLoop(prisma, {
      run,
      ignoreTestEnv: true,
      startupDelayMs: 0,
      checkIntervalMs: 1_000,
    });

    await vi.advanceTimersByTimeAsync(0);
    expect(run).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(3_000); // still in flight: no overlap
    expect(run).toHaveBeenCalledTimes(1);
    release();
    await vi.advanceTimersByTimeAsync(1_000);
    expect(run).toHaveBeenCalledTimes(2); // this one fails
    await vi.advanceTimersByTimeAsync(1_000);
    expect(run).toHaveBeenCalledTimes(3); // loop survived the failure
    expect(warn).toHaveBeenCalledWith(
      '[BackupService] Scheduled rotating backup failed:',
      expect.any(Error)
    );
    stop();
    warn.mockRestore();
  });
});
