import { Prisma } from '@prisma/client';

type LifterRowWriter = Pick<Prisma.TransactionClient, 'workoutTemplate' | 'friend'>;

/**
 * Where-clause part for routines (or friends) whose lifter isn't deleted: the exact opposite of what
 * the sweep flags, so a row whose owner is merely unknown is still listed.
 */
export const LIVE_OWNER = { NOT: { user: { deletedAt: { not: null } } } };

/**
 * Soft-deletes live routines and friends whose lifter is deleted, as DELETE /users/:id does for its
 * lifter. Catches the rows that delete didn't flag: left by older versions, or a lifter's deletion
 * pushed by a peer that kept their routines. updatedAt moves, so delta pulls carry the deletions.
 * Idempotent.
 */
export async function sweepOrphanedLifterRows(
  db: LifterRowWriter,
  now = new Date()
): Promise<{ templates: number; friends: number }> {
  const orphaned = { deletedAt: null, user: { deletedAt: { not: null } } };
  const templates = await db.workoutTemplate.updateMany({ where: orphaned, data: { deletedAt: now } });
  const friends = await db.friend.updateMany({ where: orphaned, data: { deletedAt: now } });
  return { templates: templates.count, friends: friends.count };
}
