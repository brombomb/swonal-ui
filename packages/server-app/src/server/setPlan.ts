import { z } from 'zod';
import type { PrismaClient } from '@prisma/client';

/**
 * The routine's plan for one logged set: what the step asked for when the set was logged.
 * The four plan fields are null for a free lift and for sets logged before these columns existed.
 * blockIndex is the 0-based block in the routine; stepIndex the 0-based position in its
 * flattened steps (supersets and circuits interleave by round, as the kiosk and web run them).
 *
 * `side` says which side of a one-side move's set this was: 1 = the first side, 2 = the second (a
 * routine's per-side steps, or the Free Lift side tag). It is null for every other set, also on Free
 * Lift sets of other moves and on sets logged before the column existed.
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
  side: z.number().int().min(1).max(2).nullable().optional().catch(null),
});

export type SetPlan = z.infer<typeof SetPlanSchema>;

/** The plan fields as stored: absent and null both become null. */
export function setPlanColumns(p: SetPlan) {
  return {
    targetReps: p.targetReps ?? null,
    targetWeightLb: p.targetWeightLb ?? null,
    blockIndex: p.blockIndex ?? null,
    stepIndex: p.stepIndex ?? null,
    side: p.side ?? null,
  };
}

/**
 * How many sets logged rows are: Side 1 and Side 2 of a set are two rows but one set, a side logged alone is a set.
 * Same as the kiosk's PerSide.setCount.
 */
export function loggedSetCount(
  rows: ReadonlyArray<{ side?: number | null; sessionId?: string; userId?: string | null; exerciseId?: string }>
): number {
  // A lone side never pairs with one of another workout, lifter or exercise.
  const groups = new Map<string, Array<number | null | undefined>>();
  for (const r of rows) {
    const key = `${r.sessionId ?? ''}|${r.userId ?? ''}|${r.exerciseId ?? ''}`;
    const sides = groups.get(key);
    if (sides) sides.push(r.side);
    else groups.set(key, [r.side]);
  }
  let count = 0;
  for (const sides of groups.values()) {
    count += sides.length - Math.min(sides.filter((s) => s === 1).length, sides.filter((s) => s === 2).length);
  }
  return count;
}

/**
 * The set each logged row belongs to (row id -> the id of the set's first row), rows in the order lifted: a side
 * and the last unpaired row of the exercise's other side are one set, with the same set number first. In a routine
 * (blockIndex set) only the two sides of one block's set pair, so sides left over by skipping steps stay apart.
 * Same rule as the kiosk's PerSide.setOfRows.
 */
export function setOfRows(
  rows: ReadonlyArray<{ id: string; exerciseId: string; setNumber: number; side?: number | null; blockIndex?: number | null }>
): Map<string, string> {
  const setOf = new Map<string, string>();
  const waiting: Array<(typeof rows)[number]> = [];
  for (const row of rows) {
    if (row.side !== 1 && row.side !== 2) {
      setOf.set(row.id, row.id);
      continue;
    }
    const block = row.blockIndex ?? null;
    const others = waiting.filter((o) => {
      if (o.exerciseId !== row.exerciseId || o.side === row.side) return false;
      const otherBlock = o.blockIndex ?? null;
      if (block === null && otherBlock === null) return true;
      return block === otherBlock && o.setNumber === row.setNumber;
    });
    const other = others.filter((o) => o.setNumber === row.setNumber).at(-1) ?? others.at(-1);
    if (other) waiting.splice(waiting.indexOf(other), 1);
    else waiting.push(row);
    setOf.set(row.id, other?.id ?? row.id);
  }
  return setOf;
}

/**
 * Whether a set logged on `side` keeps the lifter's Work-In turn: Side 1 does, so each partner does both sides of a
 * one-side set before the rotation hands over (after Side 2). Any other set rotates. Same rule as the kiosk
 * (PerSide.keepsWorkInTurn).
 */
export function keepsWorkInTurn(side: number | null | undefined): boolean {
  return side === 1;
}

/** Column name -> SQLite type, matching what `prisma db push` creates for the schema's `Int?` / `Float?`. */
const SET_LOG_PLAN_COLUMNS: ReadonlyArray<readonly [string, string]> = [
  ['targetReps', 'INTEGER'],
  ['targetWeightLb', 'REAL'],
  ['blockIndex', 'INTEGER'],
  ['stepIndex', 'INTEGER'],
  ['side', 'INTEGER'],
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
