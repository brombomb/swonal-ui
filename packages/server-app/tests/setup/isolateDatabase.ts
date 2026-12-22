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

// The app's shared client (db.ts keeps it on globalThis.prisma outside production) must let go of the
// copy before it's removed: Windows can't delete an open file (EBUSY). Prisma reconnects for any query
// that runs after a disconnect, such as the Nostr publish a REST workout completion starts without
// waiting, so disconnect again and retry the removal until no query holds the copy open (a query after
// that fails on the removed copy and is only logged). Bounded: a client that never lets go fails here.
const REMOVE_ATTEMPTS = 20;
const REMOVE_RETRY_MS = 100;
afterAll(async () => {
  const client = (globalThis as { prisma?: { $disconnect(): Promise<void> } }).prisma;
  for (let attempt = 1; ; attempt++) {
    await client?.$disconnect();
    try {
      fs.rmSync(tempDir, { recursive: true, force: true });
      return;
    } catch (err) {
      if ((err as NodeJS.ErrnoException).code !== 'EBUSY') throw err;
      if (attempt === REMOVE_ATTEMPTS) {
        throw new Error(`Test database copy still open after ${REMOVE_ATTEMPTS} disconnects: ${tempDir}`, { cause: err });
      }
      await new Promise((resolve) => setTimeout(resolve, REMOVE_RETRY_MS));
    }
  }
});
