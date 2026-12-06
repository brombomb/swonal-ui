import { useCallback, useState } from 'react';
import { Archive } from 'lucide-react';
import {
  loadRoutineSort,
  ROUTINE_SORT_OPTIONS,
  RoutineSort,
  saveRoutineSort,
} from '../utils/routineList';

/** The routine sort, remembered in this browser (localStorage). */
export function useRoutineSort(): [RoutineSort, (next: RoutineSort) => void] {
  const [sort, setSort] = useState<RoutineSort>(() => loadRoutineSort());
  const update = useCallback((next: RoutineSort) => {
    setSort(next);
    saveRoutineSort(next);
  }, []);
  return [sort, update];
}

/** Sort picker plus the Archived toggle, styled like the lifter filter next to it. */
export function RoutineListControls({
  sort,
  onSortChange,
  archivedView,
  onArchivedViewChange,
  archivedCount,
}: {
  sort: RoutineSort;
  onSortChange: (next: RoutineSort) => void;
  archivedView: boolean;
  onArchivedViewChange: (next: boolean) => void;
  archivedCount: number;
}) {
  return (
    <>
      <select
        aria-label="Sort routines"
        value={sort}
        onChange={(e) => onSortChange(e.target.value as RoutineSort)}
        className="elevated-pill px-2.5 py-1.5 rounded-xl text-xs font-bold outline-none"
      >
        {ROUTINE_SORT_OPTIONS.map((o) => (
          <option key={o.value} value={o.value}>
            {o.label}
          </option>
        ))}
      </select>
      <button
        type="button"
        aria-pressed={archivedView}
        onClick={() => onArchivedViewChange(!archivedView)}
        className={`px-2.5 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1 ${
          archivedView ? 'text-slate-950' : 'elevated-pill'
        }`}
        style={archivedView ? { backgroundColor: 'var(--accent-primary)' } : undefined}
        title={archivedView ? 'Back to saved routines' : 'Show archived routines'}
      >
        <Archive size={13} />
        <span>{archivedView ? 'Archived' : `Archived (${archivedCount})`}</span>
      </button>
    </>
  );
}
