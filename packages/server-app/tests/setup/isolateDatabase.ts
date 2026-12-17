import fs from 'fs';
import os from 'os';
import path from 'path';
import { afterAll, inject } from 'vitest';

// Give each test file its own copy of the seeded SQLite database so files never see each
// other's writes (e.g. the single pending_queued_workout row), whatever order or concurrency they run in.
// The source comes from the global setup (seedDatabase.ts), so this always runs, even when the shell
// sets no DATABASE_URL. DATABASE_URL is set before any server module loads, so a developer .env can't
// replace it, and SWONAL_SKIP_DOTENV keeps the rest of that .env out of tests, as in CI.
const seededDb = inject('seededDatabasePath');
const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-test-db-'));
const fileDb = path.join(tempDir, path.basename(seededDb));
fs.copyFileSync(seededDb, fileDb);
process.env.DATABASE_URL = `file:${fileDb}`;
process.env.SWONAL_SKIP_DOTENV = '1';
afterAll(async () => {
  await (globalThis as { prisma?: { $disconnect(): Promise<void> } }).prisma?.$disconnect();
  fs.rmSync(tempDir, { recursive: true, force: true });
});
