import { PrismaClient } from '@prisma/client';

/**
 * Exercise columns added after the first release, as `prisma db push` creates them from
 * prisma/schema.prisma (same names and SQLite types, all nullable). Older installs that update the
 * server without running `prisma db push` get them here at startup, the way the kiosk adds its
 * columns (ensureColumnUnlocked). Adding them first keeps a later `db push` a no-op.
 */
const EXERCISE_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [
  ['catalogKey', 'TEXT'],
  ['catalogRev', 'INTEGER'],
  ['catalogHash', 'TEXT'],
  ['catalogAppliedAt', 'DATETIME'],
  ['muscleGroups', 'TEXT'],
  ['place', 'TEXT'],
  ['sides', 'TEXT'],
  ['tracking', 'TEXT'],
];

/**
 * Adds any missing Exercise column from [EXERCISE_COLUMNS] (ALTER TABLE ... ADD COLUMN, nullable, so
 * existing rows read as "no value yet"). Never drops or changes a column. Returns the columns added.
 * A database without an Exercise table is left alone (a fresh install gets it from `db push`).
 */
export async function ensureExerciseColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  const columns = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("Exercise")');
  if (columns.length === 0) return [];
  const present = new Set(columns.map((c) => c.name));
  const added: string[] = [];
  for (const [name, sqlType] of EXERCISE_COLUMNS) {
    if (present.has(name)) continue;
    await client.$executeRawUnsafe(`ALTER TABLE "Exercise" ADD COLUMN "${name}" ${sqlType}`);
    added.push(name);
  }
  if (added.length > 0) log(`[schema] added Exercise columns: ${added.join(', ')}`);
  // Whenever it is missing, not only when catalogKey was just added: a start interrupted between the
  // column and its index would otherwise never get the index.
  const index = await client.$queryRawUnsafe<Array<{ name: string }>>(
    `SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'Exercise_catalogKey_idx'`
  );
  if (index.length === 0) {
    await client.$executeRawUnsafe('CREATE INDEX "Exercise_catalogKey_idx" ON "Exercise"("catalogKey")');
    log('[schema] added index Exercise_catalogKey_idx');
  }
  return added;
}

/** WorkoutTemplate columns added after the first release, as `prisma db push` creates them (nullable). */
const TEMPLATE_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [['archivedAt', 'DATETIME']];

/**
 * Adds any missing WorkoutTemplate column from [TEMPLATE_COLUMNS], like [ensureExerciseColumns]:
 * nullable, so existing routines read as "not archived". Never drops or changes a column. Returns
 * the columns added. A database without the table is left alone.
 */
export async function ensureTemplateColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  const columns = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("WorkoutTemplate")');
  if (columns.length === 0) return [];
  const present = new Set(columns.map((c) => c.name));
  const added: string[] = [];
  for (const [name, sqlType] of TEMPLATE_COLUMNS) {
    if (present.has(name)) continue;
    try {
      // Fixed names from the list above, never user input.
      await client.$executeRawUnsafe(`ALTER TABLE "WorkoutTemplate" ADD COLUMN "${name}" ${sqlType}`);
      added.push(name);
    } catch (err) {
      // The other process (HTTP server or MCP stdio) added it between the check and here.
      if (!/duplicate column/i.test(String(err))) throw err;
    }
  }
  if (added.length > 0) log(`[schema] added WorkoutTemplate columns: ${added.join(', ')}`);
  // The index behind lastCompletedAt (WorkoutSession @@index([templateId, completedAt])), as
  // `db push` names it. IF NOT EXISTS: the other process may add it at the same time.
  const sessions = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("WorkoutSession")');
  const index = await client.$queryRawUnsafe<Array<{ name: string }>>(
    `SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'WorkoutSession_templateId_completedAt_idx'`
  );
  if (sessions.length > 0 && index.length === 0) {
    await client.$executeRawUnsafe(
      'CREATE INDEX IF NOT EXISTS "WorkoutSession_templateId_completedAt_idx" ON "WorkoutSession"("templateId", "completedAt")'
    );
    log('[schema] added index WorkoutSession_templateId_completedAt_idx');
  }
  return added;
}

/** WorkoutSession columns added after the first release (nullable). */
const SESSION_COLUMNS: ReadonlyArray<readonly [name: string, sqlType: string]> = [
  ['heartRateSummaryJson', 'TEXT'],
];

/**
 * Adds any missing WorkoutSession column from [SESSION_COLUMNS] (nullable, idempotent).
 * Never drops or changes a column. Returns the columns added.
 */
export async function ensureSessionColumns(
  client: PrismaClient,
  log: (message: string) => void = console.log
): Promise<string[]> {
  const columns = await client.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("WorkoutSession")');
  if (columns.length === 0) return [];
  const present = new Set(columns.map((c) => c.name));
  const added: string[] = [];
  for (const [name, sqlType] of SESSION_COLUMNS) {
    if (present.has(name)) continue;
    try {
      await client.$executeRawUnsafe(`ALTER TABLE "WorkoutSession" ADD COLUMN "${name}" ${sqlType}`);
      added.push(name);
    } catch (err) {
      if (!/duplicate column/i.test(String(err))) throw err;
    }
  }
  if (added.length > 0) log(`[schema] added WorkoutSession columns: ${added.join(', ')}`);
  return added;
}
