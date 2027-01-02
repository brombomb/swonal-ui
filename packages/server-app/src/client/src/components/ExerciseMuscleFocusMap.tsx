import React, { useEffect, useId, useMemo, useState } from 'react';
import type { Exercise } from '../types';
import {
  anatomy,
  BODY_SILHOUETTE_PATHS,
  neutralAnatomy,
  type MuscleReadinessResult,
} from './MuscleRecoveryMap';
import {
  describeMuscleFocus,
  resolveExerciseFocus,
  resolveMuscleRegionStates,
  type MuscleRegionState,
} from '../utils/muscleFocusMap';

interface ExerciseMuscleFocusMapProps {
  exercise: Exercise | null | undefined;
  userId: string | null | undefined;
  refreshKey?: string | number;
  variant: 'kiosk' | 'companion';
}

const REGION_STYLE: Record<
  MuscleRegionState,
  { fill: string; fillOpacity: number; stroke: string; strokeWidth: number }
> = {
  primary: {
    fill: 'var(--accent-primary)',
    fillOpacity: 1,
    stroke: 'var(--text-primary)',
    strokeWidth: 1.55,
  },
  secondary: {
    fill: 'var(--accent-primary)',
    fillOpacity: 0.42,
    stroke: 'var(--accent-primary)',
    strokeWidth: 1.05,
  },
  'fatigue-high': {
    fill: '#fa7899',
    fillOpacity: 0.88,
    stroke: 'var(--bg-surface-solid, #1e2b40)',
    strokeWidth: 0.8,
  },
  'fatigue-mid': {
    fill: '#f39c3d',
    fillOpacity: 0.8,
    stroke: 'var(--bg-surface-solid, #1e2b40)',
    strokeWidth: 0.8,
  },
  'fatigue-low': {
    fill: '#e2be57',
    fillOpacity: 0.64,
    stroke: 'var(--bg-surface-solid, #1e2b40)',
    strokeWidth: 0.8,
  },
  neutral: {
    fill: 'var(--text-muted)',
    fillOpacity: 0.3,
    stroke: 'var(--bg-surface-solid, #1e2b40)',
    strokeWidth: 0.8,
  },
};

const MuscleFigureSvg: React.FC<{
  side: 'Front' | 'Back';
  states: Map<string, MuscleRegionState>;
  idPrefix: string;
  className?: string;
}> = React.memo(({ side, states, idPrefix, className }) => {
  const entries = Object.entries(anatomy[side]);
  return (
    <svg
      viewBox="38 12 164 309"
      aria-hidden="true"
      className={className}
    >
      <g
        fill="var(--bg-elevated, #1e293b)"
        stroke="var(--text-muted, #64748b)"
        strokeOpacity={0.5}
        strokeWidth={1}
      >
        {BODY_SILHOUETTE_PATHS.map((d, idx) => (
          <path key={`${idPrefix}-out-${side}-${idx}`} d={d} />
        ))}
      </g>
      <g
        fill="var(--text-muted, #64748b)"
        fillOpacity={0.3}
        stroke="var(--bg-surface-solid, #1e2b40)"
        strokeWidth={0.75}
      >
        {neutralAnatomy[side].map((d) => (
          <path key={`${idPrefix}-nl-${side}-${d}`} d={d} />
        ))}
        <g transform="translate(240 0) scale(-1 1)">
          {neutralAnatomy[side].map((d) => (
            <path key={`${idPrefix}-nr-${side}-${d}`} d={d} />
          ))}
        </g>
      </g>
      {entries.map(([group, paths]) => {
        const state = states.get(group) ?? 'neutral';
        const style = REGION_STYLE[state];
        const needsNeutralBase = state !== 'neutral' && state !== 'primary';
        return (
          <g key={`${side}-${group}`} data-muscle={group} data-state={state}>
            {[false, true].map((mirror) => (
              <g
                key={String(mirror)}
                transform={mirror ? 'translate(240 0) scale(-1 1)' : undefined}
              >
                {needsNeutralBase &&
                  paths.map((d) => (
                    <path
                      key={`base-${d}`}
                      d={d}
                      fill="var(--text-muted, #64748b)"
                      fillOpacity={0.3}
                      stroke="none"
                    />
                  ))}
                {paths.map((d) => (
                  <path
                    key={d}
                    d={d}
                    fill={style.fill}
                    fillOpacity={style.fillOpacity}
                    stroke={style.stroke}
                    strokeWidth={style.strokeWidth}
                  />
                ))}
              </g>
            ))}
          </g>
        );
      })}
    </svg>
  );
});

export const ExerciseMuscleFocusMap: React.FC<ExerciseMuscleFocusMapProps> = ({
  exercise,
  userId,
  refreshKey,
  variant,
}) => {
  const idPrefix = useId();
  const [readinessEntry, setReadinessEntry] = useState<{
    userId: string;
    data: MuscleReadinessResult;
  } | null>(null);

  useEffect(() => {
    if (!userId) {
      setReadinessEntry(null);
      return;
    }
    setReadinessEntry((prev) => (prev?.userId === userId ? prev : null));
    const controller = new AbortController();
    let active = true;
    (async () => {
      try {
        const res = await fetch(`/api/readiness/${encodeURIComponent(userId)}`, {
          signal: controller.signal,
        });
        if (!res.ok) {
          if (active && !controller.signal.aborted) {
            setReadinessEntry(null);
          }
          return;
        }
        const data = (await res.json()) as MuscleReadinessResult;
        if (active && !controller.signal.aborted) {
          setReadinessEntry({ userId, data });
        }
      } catch {
        // Non-blocking: muscle focus still renders without fatigue if readiness fails or aborts.
        if (active && !controller.signal.aborted) {
          setReadinessEntry(null);
        }
      }
    })();
    return () => {
      active = false;
      controller.abort();
    };
  }, [userId, refreshKey]);

  const readiness = readinessEntry && readinessEntry.userId === userId ? readinessEntry.data : null;

  const states = useMemo(
    () => resolveMuscleRegionStates(exercise, readiness?.muscles),
    [exercise, readiness]
  );
  const focus = useMemo(() => resolveExerciseFocus(exercise), [exercise]);
  const ariaLabel = useMemo(
    () => describeMuscleFocus(exercise, readiness?.muscles),
    [exercise, readiness]
  );

  if (variant === 'kiosk') {
    return (
      <div
        className="elevated-pill rounded-2xl w-[144px] h-[116px] shrink-0 px-2 py-1.5 flex flex-col justify-between"
        role="img"
        aria-label={ariaLabel}
      >
        <div className="flex-1 min-h-0 grid grid-cols-2 gap-1 items-center">
          {(['Front', 'Back'] as const).map((side) => (
            <div key={side} className="h-full min-h-0 flex flex-col items-center justify-center">
              <MuscleFigureSvg
                side={side}
                states={states}
                idPrefix={idPrefix}
                className="w-full h-full max-h-[76px]"
              />
              <span className="text-[8.5px] font-extrabold uppercase tracking-wider opacity-65 leading-none mt-0.5">
                {side}
              </span>
            </div>
          ))}
        </div>
        <div className="flex items-center justify-center gap-2 pt-0.5 text-[9px] font-bold opacity-80 leading-none">
          <span className="inline-flex items-center gap-1">
            <i
              className="inline-block w-2 h-2 rounded-full"
              style={{ backgroundColor: 'var(--accent-primary)' }}
            />
            Pri
          </span>
          <span className="inline-flex items-center gap-1">
            <i
              className="inline-block w-2 h-2 rounded-full"
              style={{ backgroundColor: 'var(--accent-primary)', opacity: 0.42 }}
            />
            Sec
          </span>
          <span className="inline-flex items-center gap-1">
            <i
              className="inline-block w-2 h-2 rounded-full"
              style={{ backgroundColor: '#f39c3d' }}
            />
            Fat
          </span>
        </div>
      </div>
    );
  }

  const primaryList = Array.from(focus.primary);
  const secondaryList = Array.from(focus.secondary);

  return (
    <div
      className="elevated-pill rounded-2xl px-3 py-2.5 flex items-center gap-3"
      role="img"
      aria-label={ariaLabel}
    >
      <div className="flex items-center gap-1.5 shrink-0">
        {(['Front', 'Back'] as const).map((side) => (
          <div key={side} className="flex flex-col items-center">
            <MuscleFigureSvg
              side={side}
              states={states}
              idPrefix={idPrefix}
              className="w-11 h-[84px]"
            />
            <span className="text-[8px] font-extrabold uppercase tracking-wider opacity-60">
              {side}
            </span>
          </div>
        ))}
      </div>
      <div className="min-w-0 flex-1 space-y-1">
        <div className="flex flex-wrap items-center gap-x-2.5 gap-y-0.5 text-[10px] font-bold opacity-80">
          <span className="inline-flex items-center gap-1">
            <i
              className="inline-block w-2 h-2 rounded-full"
              style={{ backgroundColor: 'var(--accent-primary)' }}
            />
            Primary
          </span>
          <span className="inline-flex items-center gap-1">
            <i
              className="inline-block w-2 h-2 rounded-full"
              style={{ backgroundColor: 'var(--accent-primary)', opacity: 0.42 }}
            />
            Secondary
          </span>
          <span className="inline-flex items-center gap-1">
            <i
              className="inline-block w-2 h-2 rounded-full"
              style={{ backgroundColor: '#f39c3d' }}
            />
            Fatigue
          </span>
        </div>
        {primaryList.length > 0 ? (
          <p className="text-xs font-extrabold truncate">
            {primaryList.join(' · ')}
          </p>
        ) : (
          <p className="text-xs font-semibold opacity-65 truncate">
            {exercise?.muscleGroup || 'Select a movement to view muscle focus'}
          </p>
        )}
        {secondaryList.length > 0 && (
          <p className="text-[11px] opacity-70 truncate">
            Secondary: {secondaryList.join(', ')}
          </p>
        )}
      </div>
    </div>
  );
};
