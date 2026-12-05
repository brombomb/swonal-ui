import type { WorkoutTemplate } from '../types';

/**
 * Routine list helpers for every web view that lists saved routines (Kiosk library, Companion
 * builder and picker, Settings programs). Same orders as the server's routineList.ts and the
 * kiosk's RoutineListOrder.kt.
 */
export type RoutineSort = 'newest' | 'recent' | 'name';

export const ROUTINE_SORT_OPTIONS: ReadonlyArray<{ value: RoutineSort; label: string }> = [
  { value: 'newest', label: 'Newest' },
  { value: 'recent', label: 'Recently done' },
  { value: 'name', label: 'Name A-Z' },
];

/** localStorage key: the sort is remembered per device (per browser). */
export const ROUTINE_SORT_STORAGE_KEY = 'swonal_routine_sort';

type StorageLike = Pick<Storage, 'getItem' | 'setItem'>;

function defaultStorage(): StorageLike | null {
  try {
    return typeof window !== 'undefined' ? window.localStorage : null;
  } catch {
    return null;
  }
}

export function parseRoutineSort(raw: string | null | undefined): RoutineSort {
  return raw === 'recent' || raw === 'name' ? raw : 'newest';
}

export function loadRoutineSort(storage: StorageLike | null = defaultStorage()): RoutineSort {
  try {
    return parseRoutineSort(storage?.getItem(ROUTINE_SORT_STORAGE_KEY));
  } catch {
    return 'newest';
  }
}

export function saveRoutineSort(sort: RoutineSort, storage: StorageLike | null = defaultStorage()): void {
  try {
    storage?.setItem(ROUTINE_SORT_STORAGE_KEY, sort);
  } catch {
    // Private mode / storage full: the choice just isn't remembered.
  }
}

export function isArchived(t: Pick<WorkoutTemplate, 'archivedAt'>): boolean {
  return Boolean(t.archivedAt);
}

type Sortable = Pick<WorkoutTemplate, 'name' | 'createdAt' | 'lastCompletedAt'>;

const ms = (v: string | null | undefined): number => (v ? Date.parse(v) : Number.NaN);
const byNewest = (a: Sortable, b: Sortable) => (ms(b.createdAt) || 0) - (ms(a.createdAt) || 0);
const byName = (a: Sortable, b: Sortable) =>
  a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true });

/**
 * Sorts a copy. newest: created, newest first. recent: last completed first, never-done ones
 * after (newest created first). name: A-Z ignoring case. Ties: newest, then name.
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

/** The routines one list shows: the main list (not archived) or the Archived view, sorted. */
export function visibleRoutines<T extends Sortable & Pick<WorkoutTemplate, 'archivedAt'>>(
  list: readonly T[],
  opts: { archivedView: boolean; sort: RoutineSort }
): T[] {
  return sortRoutines(
    list.filter((t) => isArchived(t) === opts.archivedView),
    opts.sort
  );
}

/** POST /api/templates/:id/archive or /unarchive (server and kiosk). True when it worked. */
export async function setRoutineArchived(templateId: string, archived: boolean): Promise<boolean> {
  try {
    const resp = await fetch(
      `/api/templates/${encodeURIComponent(templateId)}/${archived ? 'archive' : 'unarchive'}`,
      { method: 'POST' }
    );
    return resp.ok;
  } catch {
    return false;
  }
}
