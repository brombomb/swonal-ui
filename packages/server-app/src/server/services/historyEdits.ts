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

/** Update-if-newer: equal revisions keep the stored row, so a repeated push changes nothing. */
export function isNewerRevision(incoming: number | null | undefined, stored: number): boolean {
  return incoming != null && incoming > stored;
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
