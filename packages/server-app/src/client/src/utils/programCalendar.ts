export type ProgramHistory = {
  completedAtMs: number;
  exercises: string[];
  skipped?: boolean;
  volumeLb?: number;
  seconds?: number;
  loads?: Record<string, number>;
};
export const dayMs = 86_400_000;
export const WEEKDAY_NAMES = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'] as const;

// Store absolute timestamps. Convert to calendar days in the viewer's timezone, without DST drift.
export function localDay(ms: number) {
  const d = new Date(ms);
  return Date.UTC(d.getFullYear(), d.getMonth(), d.getDate()) / dayMs;
}

/** Weekday index in 0..6 (0 = Sun .. 6 = Sat) for a UTC civil day number. */
export function weekdayIndex(civilDay: number): number {
  return (((civilDay + 4) % 7) + 7) % 7;
}

/** Short weekday name ("Sun".."Sat") for a UTC civil day number. */
export function weekdayShortName(civilDay: number): (typeof WEEKDAY_NAMES)[number] {
  return WEEKDAY_NAMES[weekdayIndex(civilDay)];
}

/** Day of month (1..31) for a UTC civil day number. */
export function civilDayOfMonth(civilDay: number): number {
  return new Date(civilDay * dayMs).getUTCDate();
}

/** Short weekday + day of month, e.g. "Wed 30", "Thu 31", "Fri 1". */
export function programWeekdayDateLabel(civilDay: number): string {
  return `${weekdayShortName(civilDay)} ${civilDayOfMonth(civilDay)}`;
}

/** Full short date label, e.g. "Wed, Dec 30". */
export function programFullDateLabel(civilDay: number, locale?: string): string {
  return new Date(civilDay * dayMs).toLocaleDateString(locale, {
    weekday: 'short',
    month: 'short',
    day: 'numeric',
    timeZone: 'UTC',
  });
}

/** Human-readable slot date anchored to `today`, e.g. "Today · Wed, Dec 30", "Tomorrow · Thu, Dec 31", or "Fri, Jan 1". */
export function programSlotDateLabel(civilDay: number, today: number, locale?: string): string {
  const stamp = programFullDateLabel(civilDay, locale);
  if (civilDay === today) return `Today · ${stamp}`;
  if (civilDay === today + 1) return `Tomorrow · ${stamp}`;
  return stamp;
}

/** Option label for an upcoming workout slot, including month and workout number so repeated routines remain distinguishable. */
export function programUpcomingOptionLabel(
  slotIndex: number,
  scheduledDate: number | null | undefined,
  routineName?: string,
  locale?: string,
): string {
  const workoutNum = `Workout ${slotIndex + 1}`;
  const prefix =
    scheduledDate != null ? `${workoutNum} · ${programFullDateLabel(scheduledDate, locale)}` : workoutNum;
  return routineName ? `${prefix} · ${routineName}` : prefix;
}

/** Accessible label for a program calendar day tab, exposing today, date, and completion/scheduled/rest status. */
export function programDayTabAriaLabel(
  civilDay: number,
  options: { isToday: boolean; hasWorkout: boolean; allDone: boolean },
  locale?: string,
): string {
  const status = options.allDone
    ? 'workout completed'
    : options.hasWorkout
      ? 'workout scheduled'
      : 'rest';
  return `${options.isToday ? 'Today, ' : ''}${programFullDateLabel(civilDay, locale)}, ${status}`;
}

/** Total 7-day pages covering authored weeks, shifted sessions, and extra workouts. */
export function programWeekCount(
  startDay: number,
  dates: number[],
  extraDays: number[] = [],
  authoredWeeks = 1,
): number {
  const last = Math.max(startDay, ...dates, ...extraDays);
  return Math.max(authoredWeeks, Math.floor((last - startDay) / 7) + 1);
}

/** Clamped 0-based week page index containing `day`. */
export function programWeekPageForDay(startDay: number, day: number, totalPages: number): number {
  return Math.max(0, Math.min(Math.max(0, totalPages - 1), Math.floor((day - startDay) / 7)));
}

/** The 7 civil days belonging to `page` (0-based) anchored at `startDay`. */
export function programWeekDays(startDay: number, page: number): number[] {
  const first = startDay + Math.max(0, page) * 7;
  return Array.from({ length: 7 }, (_, i) => first + i);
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
  let previousWeekFirst: number | undefined;
  const dates: number[] = [];
  plan.weeks.forEach((week, i) =>
    week.forEach((_, j) => {
      const base = start + 7 * i + (plan.cadence?.[j] ?? Math.floor((7 * j) / week.length));
      const done = plan.history?.[dates.length];
      const actual = done && localDay(done.completedAtMs);
      const preferred = plan.run?.weekdays ?? [];
      const previous = dates[dates.length - 1];
      // Keep the first workout of each authored week at least a week apart, even after
      // missed days. Within the week, the preferred weekdays determine the remaining slots.
      const weekStart = j === 0 ? Math.max(start + 7 * i, (previousWeekFirst ?? start - 7) + 7) : start + 7 * i;
      const planned = preferred.length ? Math.max(weekStart, (previous ?? start - 1) + 1) : base + delay;
      const moved = plan.run?.moves?.[dates.length];
      let date = Math.max(today, moved ?? planned, (previous ?? start - 1) + 1);
      if (preferred.length && moved == null && actual == null) {
        while (!preferred.includes((date + 4) % 7)) date++;
      }
      date = actual ?? date;
      if (j === 0) previousWeekFirst = date;
      delay = moved != null ? date - base : Math.max(delay, date - base);
      dates.push(date);
    }),
  );
  return dates;
}
