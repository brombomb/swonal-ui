export type ProgramHistory = {
  completedAtMs: number;
  exercises: string[];
  skipped?: boolean;
  volumeLb?: number;
  seconds?: number;
  loads?: Record<string, number>;
};
export const dayMs = 86_400_000;

// Store absolute timestamps. Convert to calendar days in the viewer's timezone, without DST drift.
export function localDay(ms: number) {
  const d = new Date(ms);
  return Date.UTC(d.getFullYear(), d.getMonth(), d.getDate()) / dayMs;
}

export function calendarDays(
  plan: {
    run?: { weekdays?: number[]; moves?: Record<number, number> };
    createdAtMs: number;
    weeks: string[][];
    cadence?: number[];
    history?: ProgramHistory[];
  },
  today = localDay(Date.now()),
) {
  const start = localDay(plan.createdAtMs);
  let delay = 0;
  const dates: number[] = [];
  plan.weeks.forEach((week, i) =>
    week.forEach((_, j) => {
      const base = start + 7 * i + (plan.cadence?.[j] ?? Math.floor((7 * j) / week.length));
      const done = plan.history?.[dates.length];
      const actual = done && localDay(done.completedAtMs);
      const preferred = plan.run?.weekdays ?? [];
      const previous = dates[dates.length - 1];
      const planned = preferred.length && previous != null ? previous + 1 : base + delay;
      const moved = plan.run?.moves?.[dates.length];
      let date = Math.max(today, moved ?? planned, (previous ?? start - 1) + 1);
      if (preferred.length && moved == null && actual == null) {
        while (!preferred.includes((date + 4) % 7)) date++;
      }
      date = actual ?? date;
      delay = moved != null ? date - base : Math.max(delay, date - base);
      dates.push(date);
    }),
  );
  return dates;
}
