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

/** A lifter's sets: their own, or an older set without one in their session. */
function setsOf(userId: string, exerciseIds?: readonly string[]) {
  return {
    OR: [{ userId }, { userId: null, session: { userId } }],
    ...(exerciseIds ? { exerciseId: { in: [...exerciseIds] } } : {}),
  } satisfies Prisma.SetLogWhereInput;
}

/** A lifter's sets with at least one rep ([setsOf]). */
function countedSetsOf(userId: string, exerciseIds?: readonly string[]) {
  return { ...setsOf(userId, exerciseIds), repsCompleted: { gte: 1 } } satisfies Prisma.SetLogWhereInput;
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
  /** A set to leave out, e.g. one just logged, for the record as it stood before it. */
  excludeSetId?: string,
): Promise<LiveRecord[]> {
  const counted = {
    ...countedSetsOf(userId, exerciseIds),
    ...(excludeSetId ? { id: { not: excludeSetId } } : {}),
  } satisfies Prisma.SetLogWhereInput;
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

/** Ids per query: keeps each IN list well under SQLite's bound-parameter limit. */
const ID_CHUNK = 500;

function chunks<T>(items: readonly T[]): T[][] {
  const out: T[][] = [];
  for (let i = 0; i < items.length; i += ID_CHUNK) out.push(items.slice(i, i + ID_CHUNK));
  return out;
}

/** Each lifter's exercises among [pairs], deduplicated. */
function exercisesByLifter(pairs: Iterable<readonly [userId: string, exerciseId: string]>): Map<string, string[]> {
  const byUser = new Map<string, Set<string>>();
  for (const [userId, exerciseId] of pairs) {
    const set = byUser.get(userId) ?? new Set<string>();
    set.add(exerciseId);
    byUser.set(userId, set);
  }
  return new Map(Array.from(byUser, ([userId, ids]) => [userId, Array.from(ids)]));
}

/**
 * Brings the stored PersonalRecord of each (lifter, exercise) in [pairs] in line with the lifter's
 * counted sets here, like the kiosk does after History changes and pulls:
 *  - all of them deleted (deleted sets, or sets in deleted workouts), at least one stored with this
 *    lifter: the record is removed, so it stops showing and travelling;
 *  - a live one stored with this lifter: the record is raised to the best of those (created if
 *    missing, e.g. after another device removed it and the workout came back), never lowered: sync
 *    keeps the higher of two, so a lower value would come back from any peer, and readers use
 *    [liveRecords] anyway;
 *  - otherwise left as it is (seeded, its sets haven't arrived, or a live set is left).
 * Only a set stored with its lifter changes a record. One without (an older set, or one whose lifter
 * this server didn't know yet) is the session owner's only by inference, and a later push can name
 * another lifter: a record built from it could belong to someone else, and one removed for it could
 * be a seeded record no set can rebuild. Readers still count such a set for the owner.
 * Run after a push's records are merged, so a device still holding the old record can't bring it back.
 */
export async function reconcileStoredRecords(
  tx: Prisma.TransactionClient,
  pairs: Iterable<readonly [userId: string, exerciseId: string]>,
): Promise<void> {
  for (const [userId, exerciseIds] of exercisesByLifter(pairs)) {
    for (const ids of chunks(exerciseIds)) {
      const sets = await tx.setLog.findMany({
        where: countedSetsOf(userId, ids),
        select: {
          userId: true,
          exerciseId: true,
          weightLb: true,
          repsCompleted: true,
          deletedAtMs: true,
          session: { select: { deletedAtMs: true } },
        },
      });
      // Exercises with a deleted counted set stored with this lifter, and with any live counted set.
      const deletedOwn = new Set<string>();
      const anyLive = new Set<string>();
      const live = new Map<string, { maxWeightLb: number; oneRepMaxEst: number }>();
      for (const s of sets) {
        const own = s.userId === userId;
        if (s.deletedAtMs != null || s.session.deletedAtMs != null) {
          if (own) deletedOwn.add(s.exerciseId);
          continue;
        }
        anyLive.add(s.exerciseId);
        if (!own) continue;
        const e1rm = estimateOneRepMaxLb(s.weightLb, s.repsCompleted);
        const best = live.get(s.exerciseId);
        live.set(s.exerciseId, {
          maxWeightLb: Math.max(best?.maxWeightLb ?? 0, s.weightLb),
          oneRepMaxEst: Math.max(best?.oneRepMaxEst ?? 0, e1rm),
        });
      }
      const stored = new Map(
        (await tx.personalRecord.findMany({ where: { userId, exerciseId: { in: ids } } })).map((pr) => [pr.exerciseId, pr]),
      );
      for (const exerciseId of ids) {
        const best = live.get(exerciseId);
        const row = stored.get(exerciseId);
        if (best) {
          if (!row) {
            await tx.personalRecord.create({ data: { userId, exerciseId, ...best } });
          } else if (best.maxWeightLb > row.maxWeightLb || best.oneRepMaxEst > row.oneRepMaxEst) {
            await tx.personalRecord.update({
              where: { id: row.id },
              data: {
                maxWeightLb: Math.max(row.maxWeightLb, best.maxWeightLb),
                oneRepMaxEst: Math.max(row.oneRepMaxEst, best.oneRepMaxEst),
              },
            });
          }
        } else if (row && deletedOwn.has(exerciseId) && !anyLive.has(exerciseId)) {
          await tx.personalRecord.delete({ where: { id: row.id } });
        }
      }
    }
  }
}

/**
 * The exercises (of [exerciseIds]) whose stored record a History change may have raised past the
 * lifter's live sets: one with a counted set that was deleted (or is in a deleted workout), or a
 * live set that was edited (its revision is later than its own time: logging stamps both the same,
 * an edit stamps after), even to 0 reps, since it may have counted before the edit.
 * The stored record only goes up, so it can't follow such a change.
 */
export async function exercisesWithChangedSets(
  db: Prisma.TransactionClient,
  userId: string,
  exerciseIds: readonly string[],
): Promise<Set<string>> {
  const out = new Set<string>();
  for (const ids of chunks(exerciseIds)) {
    const rows = await db.setLog.findMany({
      where: {
        AND: [
          setsOf(userId, ids),
          {
            OR: [
              { deletedAtMs: { not: null } },
              { session: { deletedAtMs: { not: null } } },
              { revisionMs: { not: null } },
            ],
          },
        ],
      },
      select: {
        exerciseId: true,
        repsCompleted: true,
        deletedAtMs: true,
        revisionMs: true,
        timestamp: true,
        session: { select: { deletedAtMs: true } },
      },
    });
    for (const r of rows) {
      // A deletion stamps the revision too, so a deleted set counts only if it has a rep (one logged
      // with none never raised the record).
      const deleted = r.deletedAtMs != null || r.session.deletedAtMs != null;
      const edited = r.revisionMs != null && r.revisionMs > r.timestamp.getTime();
      if (deleted ? r.repsCompleted >= 1 : edited) out.add(r.exerciseId);
    }
  }
  return out;
}
