import type { useProgramInterval } from '../hooks/useProgramInterval';

export function ProgramInterval({ interval, resting }: {
  interval: ReturnType<typeof useProgramInterval>;
  resting: boolean;
}) {
  const { end, started, remaining, toggle } = interval;
  return (
    <button
      type="button"
      className="elevated-pill min-h-12 rounded-xl font-bold px-3 tabular-nums"
      disabled={resting}
      onClick={toggle}
    >
      {remaining === 0
        ? 'Time · Restart'
        : (end ? 'Pause ' : started ? 'Resume ' : 'Start ') + remaining + 's'}
    </button>
  );
}
