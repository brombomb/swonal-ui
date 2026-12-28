import type { WorkoutTemplate } from '@prisma/client';
import { prisma } from '../db';
import { LIVE_SESSION } from './historyEdits';
import { LIVE_OWNER } from './lifterRows';

/**
 * Routine list options shared by REST (`GET /api/templates`) and MCP (`list_workout_templates`).
 *
 * Archive is not delete: an archived routine keeps its id, blocks and history, can still be started
 * or queued, and comes back with unarchive. Lists hide it only when asked to (`archived=exclude`).
 * The kiosk (EmbeddedApiRouter / SwonalDatabase.listTemplates) implements the same options.
 */
export const ROUTINE_SORTS = ['newest', 'recent', 'name'] as const;
export type RoutineSort = (typeof ROUTINE_SORTS)[number];

export const ARCHIVED_FILTERS = ['exclude', 'only', 'include'] as const;
export type ArchivedFilter = (typeof ARCHIVED_FILTERS)[number];

/** `?sort=`: newest (created, default), recent (last completed session), name (A-Z). Unknown = null. */
export function parseRoutineSort(raw: unknown, fallback: RoutineSort = 'newest'): RoutineSort | null {
  if (raw === undefined || raw === null || raw === '') return fallback;
  if (typeof raw !== 'string') return null;
  const v = raw.trim().toLowerCase();
  return (ROUTINE_SORTS as readonly string[]).includes(v) ? (v as RoutineSort) : null;
}

/**
 * `?archived=`: exclude | only | include, plus the boolean spellings (false = exclude, true = only)
 * and all = include. Unknown = null (the route answers 400).
 */
export function parseArchivedFilter(raw: unknown, fallback: ArchivedFilter): ArchivedFilter | null {
  if (raw === undefined || raw === null || raw === '') return fallback;
  if (typeof raw !== 'string') return null;
  const v = raw.trim().toLowerCase();
  if (v === 'false' || v === '0') return 'exclude';
  if (v === 'true' || v === '1') return 'only';
  if (v === 'all') return 'include';
  return (ARCHIVED_FILTERS as readonly string[]).includes(v) ? (v as ArchivedFilter) : null;
}

/** When each routine was last finished: the latest completedAt of a session that used it. */
export async function lastCompletedByTemplate(templateIds: string[]): Promise<Map<string, Date>> {
  const out = new Map<string, Date>();
  if (templateIds.length === 0) return out;
  const rows = await prisma.workoutSession.groupBy({
    by: ['templateId'],
    // A workout deleted in History doesn't count as the routine's last finish.
    where: { templateId: { in: templateIds }, completedAt: { not: null }, ...LIVE_SESSION },
    _max: { completedAt: true },
  });
  for (const row of rows) {
    if (row.templateId && row._max.completedAt) out.set(row.templateId, row._max.completedAt);
  }
  return out;
}

type Sortable = { name: string; createdAt: Date | string; lastCompletedAt?: Date | string | null };

const ms = (v: Date | string | null | undefined): number => {
  if (v === null || v === undefined) return Number.NaN;
  return v instanceof Date ? v.getTime() : Date.parse(v);
};

const byNewest = (a: Sortable, b: Sortable) => (ms(b.createdAt) || 0) - (ms(a.createdAt) || 0);
const byName = (a: Sortable, b: Sortable) =>
  a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true });

/**
 * Sorts a copy. newest: created, newest first. recent: last completed first; never-done routines
 * after, newest created first. name: A-Z ignoring case (numbers in natural order). Ties fall back
 * to newest, then name, so the order is stable across devices.
 */
export function sortRoutines<T extends Sortable>(list: readonly T[], sort: RoutineSort): T[] {
  const copy = [...list];
  copy.sort((a, b) => {
    if (sort === 'name') return byName(a, b) || byNewest(a, b);
    if (sort === 'recent') {
      const la = ms(a.lastCompletedAt);
      const lb = ms(b.lastCompletedAt);
      const ha = !Number.isNaN(la);
      const hb = !Number.isNaN(lb);
      if (ha && hb && la !== lb) return lb - la;
      if (ha !== hb) return ha ? -1 : 1;
    }
    return byNewest(a, b) || byName(a, b);
  });
  return copy;
}

/**
 * Sets planned in stored blocks. A routine's blocksJson comes from sync unchecked, so a malformed
 * block or item (null, items not an array) counts 0 instead of throwing and failing the whole list.
 */
export function countPlannedSets(blocks: unknown[]): number {
  let total = 0;
  for (const b of blocks) {
    const items = b && typeof b === 'object' ? (b as { items?: unknown }).items : undefined;
    if (!Array.isArray(items)) continue;
    for (const i of items) {
      if (i && typeof i === 'object') total += Number((i as { sets?: unknown }).sets) || 0;
    }
  }
  return total;
}

export type TemplateWithLastCompleted = WorkoutTemplate & { lastCompletedAt: Date | null };

/** Live (not deleted, live lifter) routines with lastCompletedAt, filtered by archive state and sorted. */
export async function listWorkoutTemplates(opts: {
  userId?: string;
  archived?: ArchivedFilter;
  sort?: RoutineSort;
}): Promise<TemplateWithLastCompleted[]> {
  const archived = opts.archived ?? 'include';
  const rows = await prisma.workoutTemplate.findMany({
    where: {
      deletedAt: null,
      // Only routines of a live lifter, even before the orphan sweep has run.
      ...LIVE_OWNER,
      ...(opts.userId ? { userId: opts.userId } : {}),
      ...(archived === 'exclude' ? { archivedAt: null } : {}),
      ...(archived === 'only' ? { archivedAt: { not: null } } : {}),
    },
    orderBy: { createdAt: 'desc' },
  });
  const last = await lastCompletedByTemplate(rows.map((r) => r.id));
  const withLast = rows.map((r) => ({ ...r, lastCompletedAt: last.get(r.id) ?? null }));
  return sortRoutines(withLast, opts.sort ?? 'newest');
}

/**
 * Archives or restores a live routine. Archiving one that is already archived keeps its first
 * archivedAt (and writes nothing); the same for restoring one that isn't archived. Every real
 * change bumps updatedAt, so it syncs to the kiosk like any other edit. Returns null when the
 * routine doesn't exist or was deleted.
 */
export async function setTemplateArchived(templateId: string, archived: boolean): Promise<WorkoutTemplate | null> {
  const existing = await prisma.workoutTemplate.findFirst({ where: { id: templateId, deletedAt: null } });
  if (!existing) return null;
  if (archived === (existing.archivedAt !== null)) return existing;
  return prisma.workoutTemplate.update({
    where: { id: templateId },
    data: { archivedAt: archived ? new Date() : null },
  });
}
