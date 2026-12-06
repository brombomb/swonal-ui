import { z } from 'zod';
import type { PrismaClient } from '@prisma/client';

/**
 * The routine's plan for one logged set: what the step asked for when the set was logged.
 * All four are null for a free lift and for sets logged before these columns existed.
 * blockIndex is the 0-based block in the routine; stepIndex the 0-based position in its
 * flattened steps (supersets and circuits interleave by round, as the kiosk and web run them).
 *
 * The plan only describes the set, so a value outside these bounds is stored as null instead of
 * rejecting the set (or a whole sync push) over it.
 */
const planInt = (max: number) => z.number().int().min(0).max(max).nullable().optional().catch(null);

export const SetPlanSchema = z.object({
  targetReps: planInt(1000),
  targetWeightLb: z.number().min(0).max(1000).nullable().optional().catch(null),
  blockIndex: planInt(100_000),
  stepIndex: planInt(100_000),
});

export type SetPlan = z.infer<typeof SetPlanSchema>;

/** The plan fields as stored: absent and null both become null. */
export function setPlanColumns(p: SetPlan) {
  return {
    targetReps: p.targetReps ?? null,
    targetWeightLb: p.targetWeightLb ?? null,
    blockIndex: p.blockIndex ?? null,
    stepIndex: p.stepIndex ?? null,
  };
}

/** Column name -> SQLite type, matching what `prisma db push` creates for the schema's `Int?` / `Float?`. */
const SET_LOG_PLAN_COLUMNS: ReadonlyArray<readonly [string, string]> = [
  ['targetReps', 'INTEGER'],
  ['targetWeightLb', 'REAL'],
  ['blockIndex', 'INTEGER'],
  ['stepIndex', 'INTEGER'],
];

/**
 * Adds the SetLog plan columns to a database created before they existed, so an install that
 * updates its code without running `prisma db push` keeps working (Docker runs db push on start;
 * a plain `npm start` does not). Idempotent: columns already there are left alone, and the result
 * is what db push would create, so a later db push sees nothing to change. Existing rows get null.
 * Returns the columns it added.
 */
export async function ensureSetLogPlanColumns(prisma: PrismaClient): Promise<string[]> {
  const cols = await prisma.$queryRawUnsafe<Array<{ name: string }>>('PRAGMA table_info("SetLog")');
  if (cols.length === 0) return []; // no SetLog table yet: db push creates it with the columns
  const have = new Set(cols.map((c) => c.name));
  const added: string[] = [];
  for (const [name, type] of SET_LOG_PLAN_COLUMNS) {
    if (have.has(name)) continue;
    try {
      // Fixed names from the list above, never user input.
      await prisma.$executeRawUnsafe(`ALTER TABLE "SetLog" ADD COLUMN "${name}" ${type}`);
      added.push(name);
    } catch (err) {
      // Another process (the MCP stdio server) added it between the check and here.
      if (!/duplicate column/i.test(String(err))) throw err;
    }
  }
  return added;
}
