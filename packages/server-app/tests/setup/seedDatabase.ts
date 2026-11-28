import { execFileSync } from 'child_process';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import type { TestProject } from 'vitest/node';
import { seedDatabase } from '../../prisma/seed';

declare module 'vitest' {
  export interface ProvidedContext {
    seededDatabasePath: string;
  }
}

const packageRoot = path.resolve(__dirname, '../..');

/** The SQLite file a `file:` DATABASE_URL names (relative paths resolve from prisma/, like Prisma). */
export function sqlitePathFromUrl(url: string | undefined): string | null {
  const trimmed = url?.trim();
  if (!trimmed?.startsWith('file:')) return null;
  const rawPath = trimmed.slice('file:'.length).split('?')[0];
  return path.isAbsolute(rawPath) ? rawPath : path.resolve(packageRoot, 'prisma', rawPath);
}

// Global setup: pick the seeded database every test file copies (see isolateDatabase.ts).
// A seeded file named by the shell's DATABASE_URL (CI, scripts/ci-local.sh) is used as the source.
// Otherwise a fresh one is built in a temp dir, so `npm test` on a dev machine never falls through
// to the DATABASE_URL in a developer .env (prisma/data/swonal.db).
export default async function setup(project: TestProject) {
  const shellDb = sqlitePathFromUrl(process.env.DATABASE_URL);
  if (shellDb && fs.existsSync(shellDb)) {
    project.provide('seededDatabasePath', shellDb);
    return;
  }

  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-test-seed-'));
  const seededDb = path.join(tempDir, 'seed.db');
  const url = `file:${seededDb}`;
  execFileSync(path.join(packageRoot, 'node_modules', '.bin', 'prisma'), ['db', 'push', '--skip-generate'], {
    cwd: packageRoot,
    env: { ...process.env, DATABASE_URL: url },
    stdio: 'pipe',
  });
  const client = new PrismaClient({ datasources: { db: { url } } });
  try {
    await seedDatabase(client);
  } finally {
    await client.$disconnect();
  }
  project.provide('seededDatabasePath', seededDb);
  return () => fs.rmSync(tempDir, { recursive: true, force: true });
}
