import { Exercise, Prisma } from '@prisma/client';
import { estimateOneRepMaxLb } from '../utils/units';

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
 * or deleted set: it is used only where the lifter has no counted set (one with a rep) of the
 * exercise here, deleted or not (seeded records, records synced without their sets), like the
 * kiosk's derived records: a 0-rep set logged as such never earned a record, so it hides none.
 * Null when there is no record.
 */
export async function workingMaxWeightLb(
  db: Prisma.TransactionClient,
  userId: string,
  exerciseId: string,
): Promise<number | null> {
  // The set's own lifter (partner mode); an older set without one belongs to its session's owner.
  const counted = { ...countedSetsOf(userId), exerciseId } satisfies Prisma.SetLogWhereInput;
  const live = await db.setLog.aggregate({
    where: { ...counted, ...LIVE_SET },
    _max: { weightLb: true },
  });
  if (live._max.weightLb != null) return live._max.weightLb;
  if ((await db.setLog.count({ where: counted })) > 0) return null;
  const stored = await db.personalRecord.findUnique({
    where: { userId_exerciseId: { userId, exerciseId } },
    select: { maxWeightLb: true },
  });
  return stored?.maxWeightLb ?? null;
}

/** A lifter's sets with at least one rep: their own, or an older set without one in their session. */
function countedSetsOf(userId: string, exerciseIds?: readonly string[]) {
  return {
    repsCompleted: { gte: 1 },
    OR: [{ userId }, { userId: null, session: { userId } }],
    ...(exerciseIds ? { exerciseId: { in: [...exerciseIds] } } : {}),
  } satisfies Prisma.SetLogWhereInput;
}

/** A record as the readers for agents and the web show it ([liveRecords]). */
export interface LiveRecord {
  /** The stored record's id when there is one, else `userId:exerciseId` (as the kiosk does). */
  id: string;
  userId: string;
  exerciseId: string;
  maxWeightLb: number;
  oneRepMaxEst: number;
  /** When the record last rose: the later of first reaching its weight and its estimated 1RM. */
  updatedAt: Date;
  exercise: Exercise;
}

/**
 * The lifter's single-best records (heaviest weight, best estimated 1RM) from their live sets with
 * at least one rep, like the kiosk's derived records (DerivedRecords.kt). The stored PersonalRecord
 * only goes up (sync keeps the higher of two), so a deleted or lowered set would still raise it: it
 * is used as is only for an exercise the lifter has no counted set of here, deleted or not (seeded
 * records, records synced without their sets). Newest first. [exerciseIds] limits it to those.
 */
export async function liveRecords(
  db: Prisma.TransactionClient,
  userId: string,
  exerciseIds?: readonly string[],
): Promise<LiveRecord[]> {
  const counted = countedSetsOf(userId, exerciseIds);
  const live = await db.setLog.findMany({
    where: { ...counted, ...LIVE_SET },
    select: { exerciseId: true, weightLb: true, repsCompleted: true, timestamp: true },
    orderBy: [{ timestamp: 'asc' }, { id: 'asc' }],
  });
  const derived = new Map<string, { maxWeightLb: number; oneRepMaxEst: number; weightAt: Date; e1rmAt: Date }>();
  for (const s of live) {
    const e1rm = estimateOneRepMaxLb(s.weightLb, s.repsCompleted);
    const d = derived.get(s.exerciseId);
    if (!d) {
      derived.set(s.exerciseId, { maxWeightLb: s.weightLb, oneRepMaxEst: e1rm, weightAt: s.timestamp, e1rmAt: s.timestamp });
      continue;
    }
    // Strictly higher only, so each date is when the value was first reached.
    if (s.weightLb > d.maxWeightLb) {
      d.maxWeightLb = s.weightLb;
      d.weightAt = s.timestamp;
    }
    if (e1rm > d.oneRepMaxEst) {
      d.oneRepMaxEst = e1rm;
      d.e1rmAt = s.timestamp;
    }
  }
  const withSets = new Set(
    (await db.setLog.groupBy({ by: ['exerciseId'], where: counted })).map((r) => r.exerciseId),
  );
  const stored = await db.personalRecord.findMany({
    where: { userId, ...(exerciseIds ? { exerciseId: { in: [...exerciseIds] } } : {}) },
  });
  const storedIds = new Map(stored.map((pr) => [pr.exerciseId, pr.id]));
  const rows: Omit<LiveRecord, 'exercise'>[] = stored
    .filter((pr) => !withSets.has(pr.exerciseId))
    .map((pr) => ({
      id: pr.id,
      userId,
      exerciseId: pr.exerciseId,
      maxWeightLb: pr.maxWeightLb,
      oneRepMaxEst: pr.oneRepMaxEst,
      updatedAt: pr.updatedAt,
    }));
  for (const [exerciseId, d] of derived) {
    rows.push({
      id: storedIds.get(exerciseId) ?? `${userId}:${exerciseId}`,
      userId,
      exerciseId,
      maxWeightLb: d.maxWeightLb,
      oneRepMaxEst: d.oneRepMaxEst,
      updatedAt: d.weightAt > d.e1rmAt ? d.weightAt : d.e1rmAt,
    });
  }
  const exercises = new Map(
    (await db.exercise.findMany({ where: { id: { in: rows.map((r) => r.exerciseId) } } })).map((e) => [e.id, e]),
  );
  return rows
    .flatMap((r) => {
      const exercise = exercises.get(r.exerciseId);
      return exercise ? [{ ...r, exercise }] : [];
    })
    .sort((a, b) => b.updatedAt.getTime() - a.updatedAt.getTime());
}

/**
 * The exercises (of [exerciseIds]) the lifter has a deleted counted set of: a deleted set, or one in
 * a deleted workout. Their stored records may have been raised by those sets.
 */
export async function exercisesWithDeletedSets(
  db: Prisma.TransactionClient,
  userId: string,
  exerciseIds: readonly string[],
): Promise<Set<string>> {
  if (exerciseIds.length === 0) return new Set();
  const rows = await db.setLog.groupBy({
    by: ['exerciseId'],
    where: {
      AND: [
        countedSetsOf(userId, exerciseIds),
        { OR: [{ deletedAtMs: { not: null } }, { session: { deletedAtMs: { not: null } } }] },
      ],
    },
  });
  return new Set(rows.map((r) => r.exerciseId));
}
