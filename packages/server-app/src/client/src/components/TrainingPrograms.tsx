import { readCurrentTemplate } from '../utils/workoutStart';
import { useProgramShelf } from './useProgramShelf';
import { CompanionLibrary } from './CompanionLibrary';
import { CatalogImport, CatalogWorkouts } from './CatalogImport';
import { ChevronRight } from 'lucide-react';
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import {
  calendarDays,
  civilDayOfMonth,
  dayMs,
  localDay,
  programFullDateLabel,
  programSlotDateLabel,
  programWeekCount,
  programWeekDays,
  programWeekdayDateLabel,
  programWeekPageForDay,
  weekdayShortName,
  type ProgramHistory,
} from '../utils/programCalendar';
import type { Exercise, WorkoutTemplate } from '../types';

type Plan = {
  id: string;
  name: string;
  level?: string;
  description?: string;
  weeks: string[][];
  completed: number;
  createdAtMs: number;
  cadence?: number[];
  history?: ProgramHistory[];
  run?: {
    status: string;
    revision: number;
    root: string;
    weekdays: number[];
    moves: Record<number, number>;
    favorite: boolean;
    remind: boolean;
    extras: Record<string, number>;
    extraTemplates: Record<string, string>;
  };
};

const levels = ['All levels', 'Beginner', 'Intermediate', 'Advanced'];
const control = 'elevated-pill rounded-xl px-3 py-2 min-h-12 text-sm font-bold disabled:opacity-40';
const accent = { backgroundColor: 'var(--accent-primary)', color: 'var(--accent-ink-contrast, #101522)' };

type Change = (action: string, fields?: Record<string, unknown>) => void;
function Weekdays({ value, onChange }: { value: number[]; onChange: (days: number[]) => void }) {
  return (
    <fieldset className="space-y-1">
      <legend className="text-sm font-semibold">
        Training days · {value.length ? 'Custom' : 'Recommended'}
      </legend>
      <div className="flex flex-wrap gap-1">
        {['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'].map((label, i) => (
          <button
            type="button"
            key={label}
            className={control}
            aria-pressed={value.includes(i)}
            style={value.includes(i) ? accent : undefined}
            onClick={() => onChange(value.includes(i) ? value.filter((d) => d !== i) : [...value, i])}
          >
            {label}
          </button>
        ))}
      </div>
    </fieldset>
  );
}
function ConfirmProgramAction({ label, question, onConfirm }: {
  label: string;
  question: string;
  onConfirm: () => void;
}) {
  const [pending, setPending] = useState(false);
  if (!pending) return <button className={control} type="button" onClick={() => setPending(true)}>{label}</button>;
  return (
    <div role="group" aria-label={label} className="flex flex-wrap items-center gap-2">
      <span role="status">{question}</span>
      <button className={control} type="button" onClick={() => setPending(false)}>Cancel</button>
      <button className={control} type="button" onClick={() => {
        setPending(false);
        onConfirm();
      }}>Confirm {label}</button>
    </div>
  );
}

function RunControls({
  plan,
  plans,
  change,
  remove,
  templates,
  exercises,
  onStart,
  action,
  disabled,
}: {
  plan: Plan;
  plans: Plan[];
  change: Change;
  remove: () => void;
  templates: Map<string, WorkoutTemplate>;
  exercises: Exercise[];
  onStart: (t: WorkoutTemplate, extra: string) => void;
  action: string;
  disabled: boolean;
}) {
  const run = plan.run;
  const days = plan.weeks.flat();
  const [preferred, setPreferred] = useState(run?.weekdays ?? []);
  const [slot, setSlot] = useState(plan.completed);
  const today = localDay(Date.now());
  const scheduledDates = calendarDays(plan, today);
  const [date, setDate] = useState(today);
  const [extra, setExtra] = useState('');
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const original = exercises.find((e) => e.id === from);
  const compatible = exercises.filter(
    (e) =>
      original &&
      e.id !== original.id &&
      e.accessory === original.accessory &&
      e.muscleGroup === original.muscleGroup &&
      e.sides === original.sides &&
      e.tracking === original.tracking &&
      e.unilateral === original.unilateral &&
      e.place === original.place,
  );
  const workout = templates.get(days[slot]);
  const ids = new Set(workout?.blocks.flatMap((b) => b.items.map((i) => i.exerciseId)));
  const finished = plan.completed === days.length;
  const history = plan.history?.filter((h) => !h.skipped) ?? [];
  const volume = (p: Plan) => Math.round(p.history?.reduce((n, h) => n + (h.volumeLb ?? 0), 0) ?? 0);
  const previous = plans.find(
    (p) =>
      p.run?.root === run?.root && p.createdAtMs < plan.createdAtMs && p.completed === p.weeks.flat().length,
  );
  const best = new Map<string, number>();
  const initial = new Map<string, number>();
  let prs = 0;
  for (const h of history)
    for (const [name, load] of Object.entries(h.loads ?? {})) {
      if (load <= 0) continue;
      if (!initial.has(name)) initial.set(name, load);
      if (best.has(name) && load > best.get(name)!) prs++;
      best.set(name, Math.max(load, best.get(name) ?? 0));
    }
  const stamp = (day: number) => new Date(day * dayMs).toISOString().slice(0, 10);
  const active = run?.status === 'active' && !finished;
  return (
    <fieldset disabled={disabled} className="space-y-3">
      {!!plan.completed && (
        <details open={finished} className="rounded-xl p-3 border border-current/20">
          <summary className="font-bold cursor-pointer">
            {finished ? 'Run summary' : 'Progress'} ·{' '}
            {history.length === days.length
              ? '🏅 All workouts complete'
              : history.length + ' workouts logged'}
          </summary>
          <p>
            {volume(plan).toLocaleString()} lb ·{' '}
            {Math.round(history.reduce((n, h) => n + (h.seconds ?? 0), 0) / 60)} min · {prs} new run bests ·{' '}
            {Math.round((100 * history.length) / plan.completed)}% of processed days trained
          </p>
          {previous && (
            <p>
              Previous run · {volume(previous).toLocaleString()} lb · Change {volume(plan) - volume(previous)}{' '}
              lb
            </p>
          )}
          {!!best.size && <p className="font-semibold">First → best load</p>}
          {[...best].map(([name, load]) => (
            <div key={name}>
              {name} · {initial.get(name)} → {load} lb
            </div>
          ))}
        </details>
      )}
      <div className="flex flex-wrap gap-2">
        <button className={control} type="button" onClick={() => change('favorite')}>
          {run?.favorite ? '★ Favorite' : '☆ Favorite'}
        </button>
        {active && (
          <button className={control} type="button" onClick={() => change('remind')}>
            {run?.remind ? 'Reminder on' : 'Remind me'}
          </button>
        )}
        {!finished && run?.status !== 'left' && (
          <>
            <button className={control} type="button" onClick={() => change(active ? 'pause' : 'resume')}>
              {active ? 'Pause' : 'Resume program'}
            </button>
            <ConfirmProgramAction
              label="Leave"
              question="Leave this program and keep its history?"
              onConfirm={() => change('leave')}
            />
          </>
        )}
        <ConfirmProgramAction
          label={finished ? 'Repeat' : 'Restart'}
          question="Start a fresh run and keep previous progress?"
          onConfirm={() => change('repeat')}
        />
        <ConfirmProgramAction
          label="Delete"
          question={`Delete “${plan.name}”? This removes the program, its schedule and its progress, and can’t be undone. Logged workouts stay in History. Its routines are kept; library workouts are under Archived.`}
          onConfirm={remove}
        />
      </div>
      {active && (
        <details className="space-y-2">
          <summary className="cursor-pointer font-bold py-3">Schedule & exercise changes</summary>
          <Weekdays value={preferred} onChange={setPreferred} />
          <button
            type="button"
            className={control}
            onClick={() => change('schedule', { weekdays: preferred })}
          >
            Apply days and reset date changes
          </button>
          <select
            className={control + ' w-full'}
            aria-label="Upcoming workout"
            value={slot}
            onChange={(e) => {
              setSlot(+e.target.value);
              setFrom('');
              setTo('');
            }}
          >
            {days.map(
              (id, i) =>
                i >= plan.completed && (
                  <option key={i} value={i}>
                    {scheduledDates[i] != null ? programWeekdayDateLabel(scheduledDates[i]) : `Workout ${i + 1}`} ·{' '}
                    {templates.get(id)?.name}
                  </option>
                ),
            )}
          </select>
          <div className="flex gap-2 flex-wrap">
            <input
              type="date"
              aria-label="Workout date"
              className={control}
              value={stamp(date)}
              min={stamp(today)}
              onChange={(e) => {
                if (e.target.value) setDate(e.target.valueAsNumber / dayMs);
              }}
            />
            <button
              className={control}
              type="button"
              onClick={() => change('move', { index: slot, day: date })}
            >
              Move workout
            </button>
            {slot === plan.completed && (
              <ConfirmProgramAction key={slot}
                label="Skip next"
                question="Skip this workout without logging it?"
                onConfirm={() => change('skip', { index: slot })}
              />
            )}
          </div>
          <select
            className={control + ' w-full'}
            aria-label="Extra routine"
            value={extra}
            onChange={(e) => setExtra(e.target.value)}
          >
            <option value="">Add standalone routine</option>
            {[...templates.values()]
              .filter((t) => !t.archivedAt)
              .map((t) => (
                <option key={t.id} value={t.id}>
                  {t.name}
                </option>
              ))}
          </select>
          <button
            className={control}
            type="button"
            disabled={!extra}
            onClick={() => change('extra', { day: date, templateId: extra })}
          >
            Add on {stamp(date)}
          </button>
          <select
            className={control + ' w-full'}
            aria-label="Exercise to replace"
            value={from}
            onChange={(e) => {
              setFrom(e.target.value);
              setTo('');
            }}
          >
            <option value="">Replace an exercise</option>
            {exercises
              .filter((e) => ids.has(e.id))
              .map((e) => (
                <option key={e.id} value={e.id}>
                  {e.name} · {e.accessory}
                </option>
              ))}
          </select>
          {from && (
            <>
              <select
                className={control + ' w-full'}
                value={to}
                aria-label="Compatible exercise"
                onChange={(e) => setTo(e.target.value)}
              >
                <option value="">
                  {compatible.length ? 'Choose replacement' : 'No compatible replacements'}
                </option>
                {compatible.map((e) => (
                  <option key={e.id} value={e.id}>
                    {e.name}
                  </option>
                ))}
              </select>
              {[false, true].map((remaining) => (
                <button
                  type="button"
                  className={control}
                  key={String(remaining)}
                  disabled={!to}
                  onClick={() =>
                    change('replace', { index: slot, exerciseId: from, replacementId: to, remaining })
                  }
                >
                  {remaining ? 'From this workout onward' : 'This workout only'}
                </button>
              ))}
            </>
          )}
        </details>
      )}
      {active &&
        Object.entries(run.extras ?? {}).map(([n, day]) => {
          const t = templates.get(run.extraTemplates[n]);
          return (
            t && (
              <button type="button" className={control} key={n} onClick={() => onStart(t, n)}>
                {stamp(day)} · {action === 'Queue next' ? 'Queue' : 'Start'} {t.name}
              </button>
            )
          );
        })}
    </fieldset>
  );
}

function WeeklyCalendar({
  plan,
  templates,
  names,
}: {
  plan: Plan;
  templates: Map<string, WorkoutTemplate>;
  names: Map<string, string>;
}) {
  const today = localDay(Date.now());
  const dates = calendarDays(plan, today);
  const start = localDay(plan.createdAtMs);
  const totalPages = programWeekCount(start, dates, Object.values(plan.run?.extras ?? {}), plan.weeks.length);
  const end = totalPages - 1;
  const current = programWeekPageForDay(start, today, totalPages);
  const [page, setPage] = useState<number | undefined>();
  const week = Math.min(page ?? current, end);
  const weekDays = programWeekDays(start, week);
  const first = weekDays[0];
  const [selectedDay, setSelectedDay] = useState<number | undefined>();
  const activeDay = selectedDay != null && weekDays.includes(selectedDay)
    ? selectedDay
    : weekDays.includes(today)
      ? today
      : weekDays.find((d) => dates.includes(d) || Object.values(plan.run?.extras ?? {}).includes(d)) ?? first;
  const days = plan.weeks.flat();
  const label = (day: number) => programFullDateLabel(day);
  return (
    <section aria-label="Training calendar" className="space-y-2">
      <div className="flex items-center justify-between gap-2 text-sm font-semibold">
        <span>Week {week + 1} of {totalPages} · {label(first)}</span>
        <span className="text-xs opacity-75">Started {label(start)}</span>
      </div>
      <div className="grid grid-cols-3 gap-1">
        <button
          type="button"
          className={control}
          disabled={!week}
          onClick={() => {
            setPage(week - 1);
            setSelectedDay(undefined);
          }}
        >
          ‹ Prev
        </button>
        <button
          type="button"
          className={control}
          onClick={() => {
            setPage(undefined);
            setSelectedDay(today);
          }}
        >
          Today
        </button>
        <button
          type="button"
          className={control}
          disabled={week === end}
          onClick={() => {
            setPage(week + 1);
            setSelectedDay(undefined);
          }}
        >
          Next ›
        </button>
      </div>
      <div role="tablist" aria-label="Week days" className="grid grid-cols-7 gap-1">
        {weekDays.map((date) => {
          const slots = dates.flatMap((d, index) => (d === date ? [index] : []));
          const extras = Object.entries(plan.run?.extras ?? {}).filter(([, day]) => date === day);
          const hasWorkout = slots.length > 0 || extras.length > 0;
          const allDone =
            slots.length > 0 &&
            extras.length === 0 &&
            slots.every((idx) => plan.history?.[idx] && !plan.history[idx].skipped);
          const isToday = date === today;
          const isSelected = date === activeDay;
          return (
            <button
              key={date}
              type="button"
              role="tab"
              aria-selected={isSelected}
              aria-label={`${isToday ? 'Today, ' : ''}${label(date)}${hasWorkout ? ', workout scheduled' : ', rest'}`}
              onClick={() => setSelectedDay(date)}
              className="elevated-pill rounded-xl px-1 py-2 min-h-14 flex flex-col items-center justify-center text-center border transition-colors"
              style={
                isSelected
                  ? { ...accent, borderColor: 'var(--accent-primary)' }
                  : isToday
                    ? { borderColor: 'var(--accent-primary)' }
                    : undefined
              }
            >
              <span className="text-[11px] font-bold uppercase leading-tight opacity-85">
                {weekdayShortName(date)}
              </span>
              <span className="text-sm font-black leading-tight">{civilDayOfMonth(date)}</span>
              {isToday ? (
                <span className="text-[9px] font-black uppercase tracking-wide leading-none mt-0.5">
                  Today
                </span>
              ) : (
                <span className="text-[10px] leading-none mt-0.5 opacity-80" aria-hidden>
                  {allDone ? '✓' : hasWorkout ? '●' : '—'}
                </span>
              )}
            </button>
          );
        })}
      </div>
      {weekDays.map((date) => {
        const slots = dates.flatMap((d, index) => (d === date ? [index] : []));
        const extras = Object.entries(plan.run?.extras ?? {}).filter(([, day]) => date === day);
        const isToday = date === today;
        const isSelected = date === activeDay;
        return (
          <div
            key={date}
            className="p-2 text-sm rounded-xl border border-current/10"
            style={
              isToday || isSelected
                ? { borderColor: 'var(--accent-primary)' }
                : undefined
            }
          >
            <strong className="inline-flex items-center gap-1.5 flex-wrap">
              <span>{programSlotDateLabel(date, today)}</span>
              {isToday && (
                <span
                  className="text-[10px] font-black uppercase px-1.5 py-0.5 rounded-md"
                  style={accent}
                >
                  Today
                </span>
              )}
            </strong>
            {extras.map(([n]) => (
              <p key={n}>Extra · {templates.get(plan.run!.extraTemplates[n])?.name ?? 'Unavailable'}</p>
            ))}
            {!slots.length && !extras.length && <span className="opacity-70"> · Rest</span>}
            {slots.map((index) => {
              const workout = templates.get(days[index]);
              const done = plan.history?.[index];
              const exercises = done?.exercises ?? [
                ...new Set(
                  workout?.blocks.flatMap((b) =>
                    b.items.map((item) => names.get(item.exerciseId) ?? 'Unavailable'),
                  ),
                ),
              ];
              return (
                <div key={index} className="break-words">
                  <b style={{ color: 'var(--accent-ink)' }}>
                    {done?.skipped
                      ? 'Skipped'
                      : done
                        ? '✓ Done'
                        : plan.completed === index
                          ? 'Up next'
                          : 'Planned'}
                  </b>
                  {' · '}
                  {workout?.name ?? 'Unavailable'}
                  <p className="text-xs leading-relaxed opacity-80">{exercises.join(' · ')}</p>
                </div>
              );
            })}
          </div>
        );
      })}
    </section>
  );
}

// Invalidate delayed preparations when another workout is chosen, even in a sibling list.
export function useWorkoutSelection(userId?: string, tab?: string) {
  const generation = useRef(0);
  const expectedOwner = useRef<string | undefined>(undefined);
  const navigation = useRef(0);
  useLayoutEffect(() => () => { generation.current++; }, []);
  useLayoutEffect(() => { navigation.current++; }, [tab]);
  useLayoutEffect(() => {
    if (!expectedOwner.current || userId !== expectedOwner.current) generation.current++;
    expectedOwner.current = undefined;
  }, [userId]);
  return (owner?: string, deliverQueue = false) => {
    const page = navigation.current;
    expectedOwner.current = owner;
    const selected = ++generation.current;
    return () => generation.current === selected && (deliverQueue || page === navigation.current);
  };
}

async function readPlans(userId: string, signal: AbortSignal): Promise<Plan[]> {
  const response = await fetch(`/api/programs?userId=${encodeURIComponent(userId)}`, { signal, cache: 'no-store' });
  if (!response.ok) throw new Error();
  const data = await response.json();
  if (!Array.isArray(data)) throw new Error();
  return data;
}

export function TrainingPrograms({
  beginSelection,
  sessions,
  companion,
  userId,
  userName,
  exercises,
  templates,
  busy,
  onStart,
  server = false,
  action = 'Start next',
}: {
  userId: string;
  userName: string;
  exercises: Exercise[];
  templates: WorkoutTemplate[];
  busy: boolean;
  beginSelection: () => () => boolean;
  sessions: readonly unknown[];
  companion?: 'available' | 'locked';
  server?: boolean;
  action?: string;
  onStart: (template: WorkoutTemplate) => void;
}) {
  const [plans, setPlans] = useState<Plan[]>([]);
  const [browsing, setBrowsing] = useState(false);
  useEffect(() => {
    if (companion === 'locked') {
      setBrowsing(false);
      setOrder('All');
    }
  }, [companion]);
  const [workouts, setWorkouts] = useState(false);
  const [library, setLibrary] = useState<Reference[]>([]);
  const [reference, setReference] = useState<Reference>();
  const [limit, setLimit] = useState(20);
  const [expanded, setExpanded] = useState('');
  const [query, setQuery] = useState('');
  const [difficulty, setDifficulty] = useState('');
  const [length, setLength] = useState('');
  const [frequency, setFrequency] = useState('');
  const [goal, setGoal] = useState('');
  const [kind, setKind] = useState('');
  const [minutes, setMinutes] = useState('');
  const [region, setRegion] = useState('');
  const [exclude, setExclude] = useState('');
  function clearFilters() {
    setOrder('All');
    setQuery('');
    setDifficulty('');
    setLength('');
    setFrequency('');
    setGoal('');
    setKind('');
    setMinutes('');
    setRegion('');
    setExclude('');
    setLimit(20);
  }
  const [editing, setEditing] = useState(false);
  const [weeks, setWeeks] = useState<string[][]>([[]]);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [saving, setPending] = useState(false);
  const pending = loading || saving;
  const preparing = useRef<AbortController | null>(null);
  useLayoutEffect(() => () => preparing.current?.abort(), []);
  const [reload, refresh] = useState(0);
  const routines = templates.filter((t) => t.userId === userId);
  const names = new Map(exercises.map((e) => [e.id, e.name]));
  const byId = new Map(routines.map((t) => [t.id, t]));

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    readPlans(userId, controller.signal)
      .then((data) => {
        if (!controller.signal.aborted) setPlans(data);
      })
      .catch(() => {
        if (!controller.signal.aborted) {
          setPlans([]);
          setError('Could not load programs.');
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [userId, reload, templates, sessions]);

  async function startCurrent(plan: Plan, template: WorkoutTemplate, extra?: string) {
    if (busy || pending || preparing.current) return;
    const current = beginSelection();
    const controller = new AbortController();
    preparing.current = controller;
    setPending(true);
    setError('');
    try {
      const latest = await readPlans(userId, controller.signal);
      if (controller.signal.aborted || !current()) return;
      setPlans(latest);
      const p = latest.find(candidate => candidate.id === plan.id);
      const id = extra === undefined ? p?.weeks.flat()[p.completed] : p?.run?.extraTemplates[extra];
      if (!p || p.run?.status !== 'active' || p.run.revision !== plan.run?.revision ||
          p.completed !== plan.completed || id !== template.id) {
        setError('This schedule changed. Review the updated calendar before continuing.');
        return;
      }
      const verified = await readCurrentTemplate(userId, template.id, controller.signal, template);
      if (!controller.signal.aborted && current()) onStart(verified);
    } catch {
      if (!controller.signal.aborted && current()) {
        setError('Could not verify this workout. Refresh the calendar and try again.');
      }
    } finally {
      preparing.current = null;
      if (!controller.signal.aborted) setPending(false);
    }
  }

  useEffect(() => {
    const c = new AbortController();
    fetch('/api/program-library', { signal: c.signal })
      .then(async (r) => {
        if (!r.ok) return;
        const data = await r.json();
        if (Array.isArray(data) && !c.signal.aborted) setLibrary(data);
      })
      .catch(() => {}); // An optional catalog must never block local programs.
    return () => c.abort();
  }, [reload]);

  const [order, setOrder] = useState('All');
  const [highLoad, setHighLoad] = useState<string[]>([]);
  useEffect(() => {
    if (order !== 'Recommended') return;
    const controller = new AbortController();
    fetch('/api/readiness/' + encodeURIComponent(userId), { signal: controller.signal })
      .then(async (r) => {
        if (!r.ok) return;
        const { muscles }: { muscles: { group: string; recentExposure: number }[] } = await r.json();
        if (!controller.signal.aborted)
          setHighLoad(
            muscles
              .filter((m) => m.recentExposure >= 3)
              .sort((a, b) => b.recentExposure - a.recentExposure)
              .map((m) => m.group),
          );
      })
      .catch(() => {
        /* Optional readiness data */
      });
    return () => controller.abort();
  }, [order, userId, reload]);
  const [preferred, setPreferred] = useState<number[]>([]);
  const {saved, shelf, update, offline} = useProgramShelf(userId, browsing || !companion);
  const [copies, setCopies] = useState<WorkoutTemplate[]>([]);
  for (const t of copies) if (t.userId === userId && !byId.has(t.id)) byId.set(t.id, t);
  async function change(p: Plan, action: string, fields: Record<string, unknown> = {}) {
    if (pending || busy) return;
    setPending(true);
    setError('');
    try {
      const r = await fetch('/api/programs', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId, programId: p.id, action, revision: p.run?.revision, ...fields }),
      });
      if (!r.ok) throw new Error();
      if (action === 'replace' || action === 'extra') {
        const t = await fetch('/api/templates?archived=include&userId=' + encodeURIComponent(userId));
        if (t.ok) setCopies(await t.json());
      }
      setPending(false);
      refresh((n) => n + 1);
    } catch {
      setError('Could not update this run. Refresh and check your selection.');
      setPending(false);
    }
  }
  async function remove(p: Plan) {
    if (pending || busy) return;
    setPending(true);
    setError('');
    try {
      const query = new URLSearchParams({ userId });
      if (p.run) query.set('revision', String(p.run.revision));
      const r = await fetch(`/api/programs/${encodeURIComponent(p.id)}?${query}`, { method: 'DELETE' });
      if (!r.ok) throw new Error();
      setPending(false);
      refresh((n) => n + 1);
    } catch {
      setError('Could not delete this program. Refresh and try again.');
      setPending(false);
    }
  }
  const visibleLibrary = library.filter(
    (p) =>
      (order !== 'Favorites' || saved.stars.includes(p.id)) &&
      (order !== 'Recent' || saved.recent.includes(p.id)) &&
      (!difficulty || p.level === difficulty) &&
      (!length || p.weeks === Number(length)) &&
      (!frequency || p.workoutsPerWeek === Number(frequency)) &&
      (!goal || p.goals?.split(',').includes(goal)) &&
      (!kind || p.trainingType === kind) &&
      (!minutes || (p.maxSeconds ?? Infinity) <= Number(minutes) * 60) &&
      (!region || p.regions?.split(',').includes(region)) &&
      (!exclude || !p.equipment?.split(',').includes(exclude)) &&
      [p.name, p.description, p.goals, p.trainingType]
        .join(' ')
        .toLowerCase()
        .includes(query.trim().toLowerCase()),
  );
  if (order === 'Recent')
    visibleLibrary.sort((a, b) => saved.recent.indexOf(a.id) - saved.recent.indexOf(b.id));
  if (order === 'Recommended') {
    const last = plans[0]?.history?.filter((h) => !h.skipped) ?? [];
    const trainedRecently = last.some((h) => Date.now() - h.completedAtMs < dayMs);
    const first = last[0]?.loads ?? {};
    const improved = last.some((h) => Object.entries(h.loads ?? {}).some(([ex, w]) => w > first[ex]));
    const score = (p: Reference) =>
      Number(!plans.some((x) => x.name === p.name)) * 4 +
      Number((plans[0]?.level ?? 'Beginner') === p.level) * 3 +
      Number(saved.stars.includes(p.id)) * 2 +
      Number(trainedRecently && p.workoutsPerWeek <= 3) +
      Number(highLoad.length > 0 && p.workoutsPerWeek <= 3) * 2 +
      Number(highLoad.length > 0 && p.trainingType?.toLowerCase().includes('recovery')) * 3 +
      Number(improved && p.goals?.includes('Build Muscle'));
    visibleLibrary.sort((a, b) => score(b) - score(a));
  }
  const visible = plans.filter(
    (p) =>
      (order !== 'Favorites' || p.run?.favorite) &&
      order !== 'Recent' &&
      (!difficulty || (p.level ?? levels[0]) === difficulty) &&
      (!length || p.weeks.length === Number(length)) &&
      (!frequency || p.weeks.every((w) => w.length === Number(frequency))) &&
      !goal &&
      !kind &&
      !minutes &&
      !region &&
      !exclude &&
      [p.name, p.description].join(' ').toLowerCase().includes(query.trim().toLowerCase()),
  );

  function renderReference(p: Reference) {
    return (
      <div className="p-3">
        <button type="button" className={control} onClick={() => shelf('stars', p.id)}>
          {saved.stars.includes(p.id) ? '★ Favorite' : '☆ Favorite'}
        </button>
        <ReferenceSchedule
          plan={p}
          beginSelection={beginSelection}
          routines={routines}
          userId={userId}
          busy={busy || pending}
          onEnroll={() => {
            setBrowsing(false);
            clearFilters();
            setExpanded('');
            refresh((n) => n + 1);
          }}
          action={action}
          onStart={(tpl) => {
            setBrowsing(false);
            clearFilters();
            refresh((n) => n + 1);
            onStart(tpl);
          }}
          onCopy={(schedule, weekdays) => {
            setPreferred(weekdays);
            setBrowsing(false);
            clearFilters();
            setReference(p);
            setWeeks(schedule);
            setEditing(true);
            setExpanded('');
          }}
        />
      </div>
    );
  }

  return (
    <section className="surface-card rounded-3xl p-5 space-y-4">
      <div className="flex flex-wrap gap-2 items-center justify-between">
        <h2 className="font-black text-lg">
          {plans.length ? userName + ' · Training calendar' : 'Training programs'}
        </h2>
        <button
          type="button"
          className={control}
          disabled={pending}
          onClick={() => {
            setWorkouts(false);
            setEditing(!editing);
            setReference(undefined);
            setPreferred([]);
            setWeeks([[]]);
            setError('');
          }}
        >
          {editing ? 'Cancel' : '+ New program'}
        </button>
      </div>
      {error && <p role="alert">{error}</p>}
      {!editing && <>
        <CatalogImport server={server} disabled={pending || busy} onImported={() => {
          setExpanded('');
          clearFilters();
          refresh((n) => n + 1);
        }} />
        {!!library.length && <div className="grid grid-cols-2 gap-2">
          {companion && (
            <button type="button" className={control + ' col-span-full'} style={accent}
              disabled={companion === 'locked'} onClick={() => { clearFilters(); setBrowsing(true); }}>
              Program library
            </button>
          )}
          {[companion ? 'My programs' : 'Programs', 'Workouts'].map((name, i) => (
            <button key={name} type="button" className={control} aria-pressed={workouts === !!i}
              style={workouts === !!i ? accent : undefined} onClick={() => setWorkouts(!!i)}>{name}</button>
          ))}
        </div>}
      </>}
      {offline && !browsing && <p role="status">{offline}</p>}
      {companion === 'available' && browsing && (
        <CompanionLibrary
          filtersValue={saved.filters} update={update} offline={offline} library={library} programs={visibleLibrary} order={order} setOrder={setOrder}
          onOpen={id => shelf('recent', id)} renderDetail={renderReference}
          onExit={target => {
            clearFilters();
            setBrowsing(false);
            if (target === 'close') return;
            setWorkouts(target === 'workouts');
            if (target === 'create') {
              setEditing(true);
              setWeeks([[]]);
              setReference(undefined);
              setPreferred([]);
              setError('');
            }
          }}
        />
      )}
      {workouts ? (
        <CatalogWorkouts beginSelection={beginSelection} key={reload} userId={userId} disabled={busy || pending} queue={action === 'Queue next'} onStart={onStart} />
      ) : editing ? (
        <form
          className="space-y-3"
          onSubmit={async (e) => {
            e.preventDefault();
            const fields: Record<string, FormDataEntryValue> = {};
            new FormData(e.currentTarget).forEach((value, key) => { fields[key] = value; });
            setPending(true);
            setError('');
            try {
              const response = await fetch('/api/programs', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ ...fields, userId, weeks, weekdays: preferred }),
              });
              if (!response.ok) throw new Error();
              setEditing(false);
              setWeeks([[]]);
              setPreferred([]);
              setReference(undefined);
              clearFilters();
              refresh((n) => n + 1);
            } catch {
              setError('Could not save. Check the name and selected routines and try again.');
            } finally {
              setPending(false);
            }
          }}
        >
          <input
            className={control + ' w-full'}
            name="name"
            defaultValue={reference?.name.slice(0, 100)}
            aria-label="Program name"
            placeholder="Program name"
            required
            maxLength={100}
          />
          <input
            className={control + ' w-full'}
            name="description"
            defaultValue={reference?.description?.slice(0, 2000)}
            aria-label="About"
            placeholder="About this program (optional)"
            maxLength={2000}
          />
          <select className={control} name="level" defaultValue={reference?.level} aria-label="Level">
            {levels.map((l) => (
              <option key={l}>{l}</option>
            ))}
          </select>
          <Weekdays value={preferred} onChange={setPreferred} />
          {!routines.length && <p>Save a routine for this lifter first.</p>}
          {(() => {
            const builderNow = Date.now();
            const builderToday = localDay(builderNow);
            const builderDates = calendarDays(
              { createdAtMs: builderNow, weeks, run: { weekdays: preferred } },
              builderToday,
            );
            let builderSlot = 0;
            return weeks.map((week, i) => (
              <div key={i} className="space-y-2">
                <div className="flex items-center justify-between">
                  <b>Week {i + 1}</b>
                  {weeks.length > 1 && (
                    <button
                      type="button"
                      className={control}
                      onClick={() => setWeeks(weeks.filter((_, j) => i !== j))}
                    >
                      Remove week
                    </button>
                  )}
                </div>
                {week.map((id, j) => {
                  const slotDate = builderDates[builderSlot++];
                  const slotLabel =
                    slotDate != null ? programSlotDateLabel(slotDate, builderToday) : `Workout ${j + 1}`;
                  return (
                    <div key={j} className="flex items-center gap-2">
                      <span className="flex-1">
                        {slotLabel} · {byId.get(id)?.name ?? 'Unavailable'}
                      </span>
                      <button
                        type="button"
                        className={control}
                        aria-label={`Remove week ${i + 1} ${slotLabel}`}
                        onClick={() => setWeeks(weeks.map((w, k) => (k === i ? w.filter((_, d) => d !== j) : w)))}
                      >
                        Remove
                      </button>
                    </div>
                  );
                })}
                {week.length < 7 && (
                  <select
                    className={control + ' w-full'}
                    aria-label={`Add workout to week ${i + 1}`}
                    value=""
                    onChange={(e) => setWeeks(weeks.map((w, k) => (k === i ? [...w, e.target.value] : w)))}
                  >
                    <option disabled value="">
                      + Add workout
                    </option>
                    {routines.map((t) => (
                      <option value={t.id} key={t.id}>
                        {t.name}
                        {t.archivedAt ? ' (archived)' : ''}
                      </option>
                    ))}
                  </select>
                )}
              </div>
            ));
          })()}
          <div className="flex flex-wrap gap-2">
            <button
              className={control}
              type="button"
              disabled={weeks.length >= 52}
              onClick={() => setWeeks([...weeks, []])}
            >
              + Week
            </button>
            <button
              className={control}
              type="button"
              disabled={weeks.length >= 52}
              onClick={() => setWeeks([...weeks, weeks[weeks.length - 1]])}
            >
              Repeat last week
            </button>
            <button className={control} style={accent} disabled={pending || weeks.some((w) => !w.length)}>
              Save program
            </button>
          </div>
        </form>
      ) : (
        <>
          {companion && <div className="flex flex-wrap gap-2">
            {(plans.length > 1 || order === 'Favorites' || !!query) && <>
              <input className={control + ' min-w-0 flex-1'} aria-label="Search my programs"
                placeholder="Search my programs" value={query} onChange={e => setQuery(e.target.value)} />
              <button type="button" className={control} aria-pressed={order === 'Favorites'}
                style={order === 'Favorites' ? accent : undefined}
                onClick={() => setOrder(order === 'Favorites' ? 'All' : 'Favorites')}>Favorites</button>
            </>}
            <button type="button" className={control} disabled={pending} onClick={() => refresh(n => n + 1)}>Refresh</button>
          </div>}
          {!companion && <>
          <div className="flex flex-wrap gap-1">
            {['All', 'Recommended', 'Favorites', 'Recent'].map((v) => (
              <button
                key={v}
                className={control}
                style={order === v ? accent : undefined}
                type="button"
                onClick={() => setOrder(v)}
              >
                {v}
              </button>
            ))}
          </div>
          {order === 'Recommended' && (
            <p className="text-sm">
              {highLoad.length > 0 && (
                <span className="block font-bold">
                  Higher recent load · {highLoad.slice(0, 4).join(', ')} · Favoring fewer weekly sessions
                </span>
              )}
              New programs first, with your previous levels and favorites. Set goal, time, days, body area and
              equipment below.
            </p>
          )}
          <div className="grid grid-cols-2 md:grid-cols-4 gap-2">
            <input
              className={control + ' col-span-full min-w-0'}
              placeholder="Search programs"
              aria-label="Search programs"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
            />
            {(
              [
                ['level', 'Any level', difficulty, setDifficulty, levels],
                [
                  'length',
                  'Any length',
                  length,
                  setLength,
                  [...new Set([...plans.map((p) => p.weeks.length), ...library.map((p) => p.weeks)])]
                    .sort((a, b) => a - b)
                    .map((n) => [String(n), n + ' wk']),
                ],
                [
                  'days per week',
                  'Days/week',
                  frequency,
                  setFrequency,
                  [1, 2, 3, 4, 5, 6, 7].map((n) => [String(n), n + ' / week']),
                ],
                ['goal', 'Any goal', goal, setGoal, ['Build Muscle', 'Get Lean', 'Improve Fitness']],
                [
                  'training type',
                  'Training type',
                  kind,
                  setKind,
                  [...new Set(library.flatMap((p) => (p.trainingType ? [p.trainingType] : [])))].sort(),
                ],
                [
                  'max duration',
                  'Max time',
                  minutes,
                  setMinutes,
                  [20, 30, 45, 60].map((n) => [String(n), '≤ ' + n + ' min']),
                ],
                [
                  'body area',
                  'Includes area',
                  region,
                  setRegion,
                  ['Full Body', 'Upper Body', 'Lower Body', 'Core'].map((v) => [v.toUpperCase(), v]),
                ],
                [
                  'equipment',
                  'Exclude gear',
                  exclude,
                  setExclude,
                  [
                    ['StraightBar', 'No bar'],
                    ['Rope', 'No rope'],
                    ['Bench', 'No bench'],
                    ['Roller', 'No roller'],
                    ['AnkleStraps', 'No straps'],
                  ],
                ],
              ] as [string, string, string, (v: string) => void, (string | string[])[]][]
            ).map(([key, label, value, update, options]) => (
              <select
                key={key}
                className={control + ' min-w-0 text-xs !px-2'}
                aria-label={'Filter ' + key}
                value={value}
                onChange={(e) => {
                  update(e.target.value);
                  setLimit(20);
                }}
              >
                <option value="">{label}</option>
                {options.map((opt) =>
                  typeof opt === 'string' ? (
                    <option key={opt}>{opt}</option>
                  ) : (
                    <option key={opt[0]} value={opt[0]}>
                      {opt[1]}
                    </option>
                  ),
                )}
              </select>
            ))}
            <button type="button" className={control} onClick={clearFilters}>
              Clear filters
            </button>
            <button
              type="button"
              className={control}
              disabled={pending}
              onClick={() => refresh((n) => n + 1)}
            >
              Refresh
            </button>
          </div>
          </>}
          {!visible.length && (companion || !visibleLibrary.length) && (
            <p className="text-sm opacity-75">
              {pending
                ? 'Loading…'
                : plans.length || (!companion && library.length)
                  ? 'No matches.'
                  : 'Build a week from saved routines, then repeat or customize it.'}
            </p>
          )}
          {visible.map((p) => {
            const days = p.weeks.flat();
            const next = byId.get(days[p.completed]);
            const planToday = localDay(Date.now());
            const planDates = calendarDays(p, planToday);
            let index = 0;
            return (
              <details
                key={p.id}
                open={
                  p ===
                  (visible.find((v) => v.run?.status === 'active' && v.completed < v.weeks.flat().length) ??
                    visible[0])
                }
                className="elevated-pill p-4 rounded-2xl space-y-3"
              >
                <summary className="cursor-pointer font-bold break-words">
                  {p.name}
                  <div className="mt-1 text-sm opacity-75">
                    {p.level ?? levels[0]} · {p.weeks.length} wk ·{' '}
                    {p.history?.filter((h) => !h.skipped).length ?? p.completed}/{days.length} complete ·{' '}
                    {p.completed === days.length ? 'Finished' : p.run?.status}
                  </div>
                  <progress
                    className="w-full h-2"
                    style={{ accentColor: 'var(--accent-primary)' }}
                    value={p.completed}
                    max={days.length}
                  />
                </summary>

                <RunControls
                  key={p.run?.revision}
                  plan={p}
                  plans={plans}
                  templates={byId}
                  exercises={exercises}
                  disabled={busy || pending}
                  change={(a, f) => change(p, a, f)}
                  remove={() => void remove(p)}
                  action={action}
                  onStart={(tpl, extra) => void startCurrent(p, tpl, extra)}
                />
                {p.run?.remind &&
                  p.run.status === 'active' &&
                  calendarDays(p)[p.completed] === localDay(Date.now()) && <b>Due today · {next?.name}</b>}
                {next && p.run?.status === 'active' && (
                  <p className="text-sm">
                    Equipment ·{' '}
                    {[
                      ...new Set(
                        next.blocks.flatMap((b) =>
                          b.items.map(
                            (i) =>
                              i.accessory ??
                              exercises.find((e) => e.id === i.exerciseId)?.accessory ??
                              'Check setup',
                          ),
                        ),
                      ),
                    ].join(' · ')}
                  </p>
                )}
                {p.run?.status !== 'active' ? null : next ? (
                  <button
                    className={control + ' w-full'}
                    style={accent}
                    disabled={busy || pending}
                    type="button"
                    onClick={() => void startCurrent(p, next)}
                  >
                    {action} · {next.name}
                  </button>
                ) : (
                  <b>{p.completed === days.length ? 'Program complete' : 'Next workout unavailable'}</b>
                )}
                <WeeklyCalendar plan={p} templates={byId} names={names} />
                <p className="text-sm break-words">{p.description}</p>
                {p.weeks.map((week, i) => (
                  <div key={i}>
                    <h3 className="font-extrabold mb-1">Week {i + 1}</h3>
                    {week.map((id, j) => {
                      const n = index++;
                      const dateLabel =
                        planDates[n] != null ? programSlotDateLabel(planDates[n], planToday) : `Workout ${j + 1}`;
                      return (
                        <p
                          key={j}
                          className="text-sm py-1"
                          style={n === p.completed ? { color: 'var(--accent-ink)' } : undefined}
                        >
                          {dateLabel} · {byId.get(id)?.name ?? 'Unavailable'}{' '}
                          {p.history?.[n]?.skipped
                            ? 'Skipped'
                            : n < p.completed
                              ? '✓'
                              : n === p.completed
                                ? '· Next'
                                : ''}
                        </p>
                      );
                    })}
                  </div>
                ))}
              </details>
            );
          })}
          {!companion && <>
          {!!visibleLibrary.length && (
            <h3 className="font-bold">Program library · {visibleLibrary.length}</h3>
          )}
          <div className="space-y-2">
            {visibleLibrary.slice(0, limit).map((p) => (
              <article key={p.id} className="elevated-pill rounded-xl">
                <button
                  type="button"
                  className="w-full grid grid-cols-[minmax(0,1fr)_auto_auto] items-center gap-2 sm:gap-5 px-3 sm:px-5 py-2 text-left min-h-14"
                  aria-expanded={expanded === p.id}
                  onClick={() => {
                    if (expanded !== p.id) shelf('recent', p.id);
                    setExpanded(expanded === p.id ? '' : p.id);
                  }}
                >
                  <span className="min-w-0">
                    <span className="block font-extrabold text-sm sm:text-lg break-words">{p.name}</span>
                    <span className="block text-xs sm:text-sm opacity-75">
                      {p.weeks} {p.weeks === 1 ? 'week' : 'weeks'} · {p.workoutsPerWeek}/wk · {p.workouts}{' '}
                      {p.workouts === 1 ? 'workout' : 'workouts'}
                    </span>
                  </span>
                  <span className="text-right text-xs sm:text-sm">
                    {!!p.maxSeconds && (
                      <span className="block font-bold sm:text-base">
                        Up to {Math.ceil(p.maxSeconds / 60)} min
                      </span>
                    )}
                    <span className="block opacity-75">{p.level}</span>
                  </span>
                  <ChevronRight size={20} aria-hidden className={expanded === p.id ? 'rotate-90' : ''} />
                </button>
                {expanded === p.id && renderReference(p)}
              </article>
            ))}
          </div>
          {visibleLibrary.length > limit && (
            <button type="button" className={control} onClick={() => setLimit(limit + 20)}>
              Show more
            </button>
          )}
          </>}
        </>
      )}
    </section>
  );
}

export type Reference = Pick<Plan, 'id' | 'name' | 'description' | 'level'> & {
  goals?: string;
  trainingType?: string;
  maxSeconds?: number;
  equipment?: string;
  regions?: string;
  weeks: number;
  workoutsPerWeek: number;
  workouts: number;
};
type LibraryDay = {
  number: number;
  week: number;
  day: number;
  title: string;
  seconds?: number;
  workoutId: string;
};

function ReferenceSchedule({
  beginSelection,
  plan,
  routines,
  onCopy,
  onStart,
  onEnroll,
  userId,
  action,
  busy,
}: {
  onEnroll: () => void;
  onStart: (template: WorkoutTemplate) => void;
  userId: string;
  action: string;
  busy: boolean;
  plan: Reference;
  routines: WorkoutTemplate[];
  beginSelection: () => () => boolean;
  onCopy: (weeks: string[][], weekdays: number[]) => void;
}) {
  const [days, setDays] = useState<LibraryDay[]>([]);
  const [links, setLinks] = useState<Record<string, string>>({});
  const [failed, setFailed] = useState(false);
  const [preparing, setPreparing] = useState(false);
  const [notice, setNotice] = useState('');
  const [preferred, setPreferred] = useState<number[]>([]);
  const [customize, setCustomize] = useState(false);
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);
  async function startLibrary() {
    if (busy || request.current) return;
    const current = beginSelection();
    const enrollOnly = preferred.length > 0 && !preferred.includes(new Date().getDay());
    const controller = new AbortController();
    request.current = controller;
    setPreparing(true);
    setNotice('');
    try {
      const response = await fetch('/api/programs', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        signal: controller.signal,
        body: JSON.stringify({ userId, libraryId: plan.id, weekdays: preferred }),
      });
      const result = await response.json();
      if (!response.ok) {
        setNotice(result.error || 'Program unavailable.');
        return;
      }
      const program: Plan = result;
      if (program.run?.status === 'left') {
        setNotice('Restart this program from history.');
        return;
      }
      if (controller.signal.aborted || !current()) return;
      if (enrollOnly || program.run?.status !== 'active' ||
          (preferred.length && calendarDays(program)[program.completed] > localDay(Date.now()))) {
        onEnroll();
        return;
      }
      const id = program.weeks.flat()[program.completed];
      if (!id) {
        setNotice('Program complete');
        return;
      }
      const latest = (await readPlans(userId, controller.signal)).find(p => p.id === program.id);
      if (!controller.signal.aborted && current()) {
        if (latest?.run?.status !== 'active' || latest.run.revision !== program.run.revision ||
            latest.completed !== program.completed || latest.weeks.flat()[latest.completed] !== id) onEnroll();
        else {
          const next = await readCurrentTemplate(userId, id, controller.signal);
          if (!controller.signal.aborted && current()) onStart(next);
        }
      }
    } catch {
      if (!controller.signal.aborted)
        setNotice('Could not prepare the next workout. Check the program and try again.');
    } finally {
      request.current = null;
      if (!controller.signal.aborted) setPreparing(false);
    }
  }
  useEffect(() => {
    const c = new AbortController();
    fetch(`/api/program-library?id=${encodeURIComponent(plan.id)}`, { signal: c.signal })
      .then(async (r) => {
        if (!r.ok) throw new Error();
        const data = await r.json();
        if (!c.signal.aborted) setDays(data);
      })
      .catch(() => {
        if (!c.signal.aborted) setFailed(true);
      });
    return () => c.abort();
  }, [plan.id]);
  if (failed) return <p>Could not load the schedule.</p>;
  if (!days.length) return <p>Loading schedule…</p>;
  const weeks = Array.from({ length: plan.weeks }, (_, i) => days.filter((d) => d.week === i + 1));
  return (
    <div className="space-y-3">
      <p className="text-sm font-bold">{[plan.goals, plan.trainingType].filter(Boolean).join(' · ')}</p>
      <p className="text-sm">{plan.description}</p>
      <Weekdays value={preferred} onChange={setPreferred} />
      <button
        type="button"
        className={control + ' w-full'}
        style={accent}
        disabled={busy || preparing}
        onClick={startLibrary}
      >
        {preparing
          ? 'Preparing workouts…'
          : preferred.length && !preferred.includes(new Date().getDay())
            ? 'Enroll for next training day'
            : action === 'Queue next'
              ? 'Queue program workout'
              : 'Start or resume program'}
      </button>
      <p className="text-sm">
        V1 modes and personal weights. Check the load before lifting. New exercises start at 5 lb.
      </p>
      {notice && <p role="alert">{notice}</p>}
      <button type="button" className={control} disabled={preparing} onClick={() => setCustomize(!customize)}>
        {customize ? 'Close customization' : 'Use my saved routines'}
      </button>
      {weeks.map((week, i) => (
        <div key={i}>
          <h4 className="font-bold">Week {i + 1}</h4>
          {week.map((d) => (
            <div key={d.number} className="text-sm py-2">
              <WorkoutSets day={d} />
              {customize && (
                <select
                  aria-label={`Week ${d.week} day ${d.day} routine`}
                  className={control + ' w-full mt-1'}
                  value={links[d.number] ?? ''}
                  onChange={(e) => setLinks({ ...links, [d.number]: e.target.value })}
                >
                  <option value="">Choose a saved routine</option>
                  {routines.map((t) => (
                    <option key={t.id} value={t.id}>
                      {t.name}
                    </option>
                  ))}
                </select>
              )}
            </div>
          ))}
        </div>
      ))}
      {customize && (
        <button
          type="button"
          className={control}
          style={accent}
          disabled={weeks.some((w) => !w.length || w.length > 7 || w.some((d) => !links[d.number]))}
          onClick={() => onCopy(weeks.map((w) => w.map((d) => links[d.number])), preferred)}
        >
          Review my version
        </button>
      )}
    </div>
  );
}

type LibrarySet = {
  position: number;
  block: number | null;
  movement: string;
  matchMethod?: string;
  exerciseId?: string | null;
  swonalName?: string | null;
  reps: number | null;
  seconds: number | null;
  side?: string;
  repetition?: number;
  repetitionTotal?: number;
  note?: string;
  modes?: string;
  warmUp?: number;
  weightPercentage?: number;
};

function WorkoutSets({ day }: { day: LibraryDay }) {
  const [open, setOpen] = useState(false);
  const [sets, setSets] = useState<LibrarySet[]>();
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    if (!open || sets) return;
    const c = new AbortController();
    setFailed(false);
    fetch(`/api/program-library?workoutId=${encodeURIComponent(day.workoutId)}`, { signal: c.signal })
      .then(async (response) => {
        if (!response.ok) throw new Error();
        const data = await response.json();
        if (!c.signal.aborted) setSets(data);
      })
      .catch(() => {
        if (!c.signal.aborted) setFailed(true);
      });
    return () => c.abort();
  }, [day.workoutId, open, sets]);
  return (
    <>
      <button
        type="button"
        className="flex gap-2 items-center text-left w-full min-h-12"
        aria-expanded={open}
        onClick={() => setOpen(!open)}
      >
        <b style={{ color: 'var(--accent-ink)' }}>D{day.day}</b>
        <span className="flex-1">{day.title}</span>
        {day.seconds ? <span className="text-xs opacity-70">{Math.round(day.seconds / 60)} min</span> : null}
        <span aria-hidden>{open ? '−' : '+'}</span>
      </button>
      {open && (
        <div className="pb-2">
          {failed
            ? 'Unable to load sets.'
            : !sets
              ? 'Loading sets…'
              : !sets.length
                ? 'No sets available.'
                : null}
          {sets?.map((s, i) => (
            <div key={s.position} className="py-1">
              {(!i || s.block !== sets[i - 1].block) && (
                <h5 className="font-bold mt-2">{s.block ? `Block ${s.block}` : 'Sets'}</h5>
              )}
              <div>
                {s.position}. {s.movement} {s.side && s.side !== 'Both' ? s.side : ''}
              </div>
              {s.matchMethod !== 'rest' && (
                <small>
                  {s.exerciseId
                    ? s.swonalName === s.movement
                      ? '✓ Swonal'
                      : 'Swonal · ' + s.swonalName
                    : 'Unmapped'}
                </small>
              )}
              <div className="text-xs opacity-75">
                {[
                  s.repetition && s.repetitionTotal ? `Set ${s.repetition} of ${s.repetitionTotal}` : '',
                  s.note,
                  s.reps ? `${s.reps} reps` : '',
                  s.seconds ? `${s.seconds} sec` : '',
                  s.warmUp ? 'Warm-up' : '',
                  s.modes,
                  s.weightPercentage ? `${s.weightPercentage}%` : '',
                ]
                  .filter(Boolean)
                  .join(' · ')}
              </div>
            </div>
          ))}
        </div>
      )}
    </>
  );
}
