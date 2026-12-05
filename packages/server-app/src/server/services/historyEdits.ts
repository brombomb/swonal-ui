import { Prisma } from '@prisma/client';

// History edits and deletion marks (docs/history-design.md §13, PR 14b). Kiosks edit a set's
// weight/reps and mark sets and workouts deleted; sync carries those with each row's revision (the
// kiosk's updated_at_ms), and a row takes a pushed or pulled change only when its revision is newer.
// Deleted rows stay stored (so sync can tell every device) and are left out of every other read.

/**
 * A stored set's revision. Rows synced before PR 14b have none: their set time stands in, the
 * earliest any edit of the set can be, so any later edit wins and an unedited copy changes nothing.
 */
export function setRevisionMs(row: { revisionMs: number | null; timestamp: Date }): number {
  return row.revisionMs ?? row.timestamp.getTime();
}

/** A stored workout's revision; one synced before PR 14b falls back to its start time. */
export function sessionRevisionMs(row: { revisionMs: number | null; startedAt: Date }): number {
  return row.revisionMs ?? row.startedAt.getTime();
}

/**
 * The latest history time (deletion mark or revision) stored or sent: the end of year 9999, which no
 * real clock reaches. Later values saturate to it.
 */
export const MAX_HISTORY_MS = 253402300799999; // 9999-12-31T23:59:59.999Z

/** Whole milliseconds (kiosks decode them as integers), saturated at [MAX_HISTORY_MS]. */
export function clampHistoryMs(v: number): number {
  return Math.min(Math.trunc(v), MAX_HISTORY_MS);
}

/**
 * Update-if-newer: equal revisions keep the stored row, so a repeated push changes nothing. At the
 * ceiling no later revision exists, so there an equal one wins: a kiosk re-stamping a row it must
 * keep (revision + 1, saturated back to the ceiling) still takes effect instead of being refused.
 */
export function isNewerRevision(incoming: number | null | undefined, stored: number): boolean {
  if (incoming == null) return false;
  // A row from before PR 14b uses its set or start time as its revision, which can lie past the
  // ceiling: compare it saturated too, so a capped repair isn't refused.
  const capped = clampHistoryMs(stored);
  return incoming > capped || (incoming === capped && capped >= MAX_HISTORY_MS);
}

/** Where-clause for a live (not deleted) workout. */
export const LIVE_SESSION = { deletedAtMs: null } satisfies Prisma.WorkoutSessionWhereInput;

/** Where-clause for a live set in a live workout. */
export const LIVE_SET = {
  deletedAtMs: null,
  session: LIVE_SESSION,
} satisfies Prisma.SetLogWhereInput;

/**
 * Sets a workout's totalVolume to the sum of its live sets (rounded to 0.1 lb, like logging). A
 * workout with no set rows at all keeps its stored total: its sets may not have reached this server.
 */
export async function recomputeSessionVolume(tx: Prisma.TransactionClient, sessionId: string): Promise<void> {
  const rows = await tx.setLog.count({ where: { sessionId } });
  if (rows === 0) return;
  const agg = await tx.setLog.aggregate({
    where: { sessionId, deletedAtMs: null },
    _sum: { volumeLb: true },
  });
  await tx.workoutSession.update({
    where: { id: sessionId },
    data: { totalVolume: Math.round((agg._sum.volumeLb ?? 0) * 10) / 10 },
  });
}

/**
 * The lifter's heaviest weight on an exercise for picking a working weight (partner rotation,
 * overload hint), from their live sets with at least one rep, like the kiosk's derived records.
 * The stored PersonalRecord only goes up (sync keeps the higher of two), so it can't follow an edited
 * or deleted set: it is used only where the lifter has no set of the exercise here at all, deleted,
 * 0-rep or not (seeded records, records synced without their sets). Null when there is no record.
 */
export async function workingMaxWeightLb(
  db: Prisma.TransactionClient,
  userId: string,
  exerciseId: string,
): Promise<number | null> {
  // The set's own lifter (partner mode); an older set without one belongs to its session's owner.
  const lifters = {
    exerciseId,
    OR: [{ userId }, { userId: null, session: { userId } }],
  } satisfies Prisma.SetLogWhereInput;
  const live = await db.setLog.aggregate({
    where: { ...lifters, repsCompleted: { gte: 1 }, ...LIVE_SET },
    _max: { weightLb: true },
  });
  if (live._max.weightLb != null) return live._max.weightLb;
  // Any set here, whatever its reps: a set synced as edited to 0 reps (sync takes it, though the
  // kiosk's editor doesn't offer it) mustn't bring back the record it no longer earns.
  if ((await db.setLog.count({ where: lifters })) > 0) return null;
  const stored = await db.personalRecord.findUnique({
    where: { userId_exerciseId: { userId, exerciseId } },
    select: { maxWeightLb: true },
  });
  return stored?.maxWeightLb ?? null;
}
