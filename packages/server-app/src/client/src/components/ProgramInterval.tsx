import type { useProgramInterval } from '../hooks/useProgramInterval';
import { timedPhaseLabel } from '../utils/timedSet';

export function ProgramInterval({
  interval,
  resting,
  weightEngaged = false,
  onSkip,
  compact = false,
  freeLiftDuration,
  onCycleFreeLiftDuration,
  accentTextColor = '#061018',
}: {
  interval: ReturnType<typeof useProgramInterval>;
  resting: boolean;
  weightEngaged?: boolean;
  onSkip?: () => void;
  compact?: boolean;
  freeLiftDuration?: number | null;
  onCycleFreeLiftDuration?: () => void;
  accentTextColor?: string;
}) {
  const { phase, formatted, isOffTonal, progress, toggle } = interval;
  const active = phase === 'count_in' || phase === 'work';
  const label = timedPhaseLabel(phase, isOffTonal, weightEngaged);

  const primaryLabel =
    phase === 'count_in'
      ? 'Start Now'
      : phase === 'work'
        ? 'Pause'
        : phase === 'paused'
          ? 'Resume'
          : phase === 'completed'
            ? 'Restart'
            : 'Start';

  const showSkip = !!onSkip && (isOffTonal || phase === 'count_in') && !weightEngaged;

  const size = compact ? 72 : 80;
  const strokeWidth = compact ? 5 : 6;
  const r = (size - strokeWidth) / 2;
  const circumference = 2 * Math.PI * r;
  const dashOffset = circumference * (1 - Math.max(0, Math.min(1, progress)));

  return (
    <div className={`flex flex-wrap items-center ${compact ? 'gap-2.5' : 'gap-4'}`}>
      <div className="flex flex-col items-start">
        <p
          className={`uppercase tracking-widest font-bold ${compact ? 'text-[10px]' : 'text-xs'}`}
          style={{ color: active ? 'var(--accent-ink)' : 'var(--text-muted)' }}
        >
          {label}
        </p>
        {phase === 'count_in' && (
          <p className="text-[10px] uppercase tracking-wider font-semibold opacity-65">
            COUNT IN
          </p>
        )}
      </div>

      {/* Circular seconds-only countdown indicator replacing the rep count */}
      <button
        type="button"
        disabled={resting}
        onClick={toggle}
        aria-label={`${label} ${formatted}`}
        className="relative flex items-center justify-center rounded-full shrink-0 transition active:scale-95 disabled:opacity-50"
        style={{ width: size, height: size }}
      >
        <svg className="-rotate-90 absolute inset-0" width={size} height={size} viewBox={`0 0 ${size} ${size}`}>
          <circle
            cx={size / 2}
            cy={size / 2}
            r={r}
            fill={active ? 'var(--accent-muted)' : 'var(--bg-elevated)'}
            stroke="var(--border-subtle)"
            strokeWidth={strokeWidth}
          />
          <circle
            cx={size / 2}
            cy={size / 2}
            r={r}
            fill="transparent"
            stroke={active ? 'var(--accent-primary)' : 'var(--text-muted)'}
            strokeOpacity={active ? 1 : 0.45}
            strokeWidth={strokeWidth}
            strokeDasharray={circumference}
            strokeDashoffset={dashOffset}
            strokeLinecap="round"
            className="transition-all duration-150"
          />
        </svg>
        <span
          className={`relative font-mono tabular-nums font-black leading-none ${compact ? 'text-xl' : 'text-2xl'}`}
          style={{ color: active ? 'var(--accent-ink)' : 'var(--text-primary)' }}
        >
          {formatted}
        </span>
      </button>

      <div className="flex items-center gap-2 flex-wrap">
        <button
          type="button"
          className="min-h-12 min-w-[88px] rounded-xl font-extrabold px-4 text-sm whitespace-nowrap shrink-0 border-2 transition hover:opacity-90 disabled:opacity-45"
          style={{
            backgroundColor: 'var(--accent-primary)',
            borderColor: 'var(--accent-primary)',
            color: accentTextColor,
          }}
          disabled={resting}
          onClick={toggle}
        >
          {primaryLabel}
        </button>
        {showSkip && (
          <button
            type="button"
            className="elevated-pill min-h-12 min-w-[68px] rounded-xl font-bold px-3.5 text-sm whitespace-nowrap shrink-0 opacity-90 hover:opacity-100 transition"
            onClick={onSkip}
          >
            Skip
          </button>
        )}
        {onCycleFreeLiftDuration && freeLiftDuration != null && (
          <button
            type="button"
            className="elevated-pill min-h-12 rounded-xl font-bold px-3 text-xs font-mono tabular-nums whitespace-nowrap shrink-0 opacity-85 hover:opacity-100 transition"
            title="Cycle Free Lift timer duration or turn off"
            onClick={onCycleFreeLiftDuration}
          >
            {freeLiftDuration}s ↻
          </button>
        )}
      </div>
    </div>
  );
}
