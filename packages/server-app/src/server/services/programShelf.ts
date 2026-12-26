import type { Prisma, ProgramShelf } from '@prisma/client';
import { z } from 'zod';
import { prisma } from '../db';

const id = z.string().min(1).max(128);
const filters = z.partialRecord(
  z.enum(['Level', 'Length', 'Days/week', 'Training type', 'Goal', 'Max time', 'Body area', 'Exclude gear']),
  z.string().max(128),
);
const lists = {
  stars: z.array(id).max(5000).default([]),
  recent: z.array(id).max(20).default([]),
  filters: filters.default({}),
};
export const shelfSchema = z.object({ userId: id, updatedAtMs: z.number().int().nonnegative(), ...lists });
type Shelf = z.infer<typeof shelfSchema>;
export const editSchema = z.discriminatedUnion('action', [
  z.object({ action: z.literal('favorite'), id, enabled: z.boolean() }),
  z.object({ action: z.literal('view'), id }),
  z.object({ action: z.literal('filter'), filters }),
  z.object({ action: z.literal('reset') }),
  z.object({ action: z.literal('merge'), ...lists }),
]);
export const unpackShelf = (row: ProgramShelf) => shelfSchema.parse(JSON.parse(row.data));
export async function saveShelf(tx: Prisma.TransactionClient, shelf: Shelf) {
  const userId = shelf.userId;
  const data = JSON.stringify(shelf);
  await tx.programShelf.upsert({ where: { userId }, create: { userId, data }, update: { data } });
}
export async function syncShelf(tx: Prisma.TransactionClient, shelf: Shelf) {
  const stored = await tx.programShelf.findUnique({ where: { userId: shelf.userId } });
  if (!stored || unpackShelf(stored).updatedAtMs < shelf.updatedAtMs) await saveShelf(tx, shelf);
}
export function programShelf(userId: string, edit?: z.infer<typeof editSchema>) {
  return prisma.$transaction(async (tx) => {
    const user = await tx.user.findFirst({
      where: { id: userId, deletedAt: null },
      select: { programShelf: true },
    });
    if (!user) return null;
    const shelf: Shelf = user.programShelf
      ? unpackShelf(user.programShelf)
      : { userId, stars: [], recent: [], filters: {}, updatedAtMs: 0 };
    if (!edit) return shelf;
    switch (edit.action) {
      case 'favorite':
        shelf.stars = edit.enabled
          ? [...new Set([...shelf.stars, edit.id])]
          : shelf.stars.filter((v) => v !== edit.id);
        break;
      case 'view':
        shelf.recent = [edit.id, ...shelf.recent.filter((v) => v !== edit.id)].slice(0, 20);
        break;
      case 'filter':
        shelf.filters = { ...shelf.filters, ...edit.filters };
        break;
      case 'reset':
        shelf.filters = {};
        break;
      case 'merge':
        shelf.stars = [...new Set([...shelf.stars, ...edit.stars])];
        shelf.recent = [...new Set([...shelf.recent, ...edit.recent])].slice(0, 20);
        if (!user.programShelf) shelf.filters = edit.filters;
        break;
    }
    shelf.filters = Object.fromEntries(Object.entries(shelf.filters).filter(([, v]) => v));
    shelf.updatedAtMs = Math.max(Date.now(), shelf.updatedAtMs + 1);
    await saveShelf(tx, shelfSchema.parse(shelf));
    return shelf;
  });
}
