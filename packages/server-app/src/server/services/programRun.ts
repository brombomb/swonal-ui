import { z } from 'zod';

const id = z.string().trim().min(1).max(128);
const ms = z.number().int().positive().max(8640000000000000);
const day = z.number().int().min(0).max(365000);
const slot = z.number().int().min(0).max(363);
const index = z.string().regex(/^(0|[1-9]\d{0,2})$/).refine((key) => Number(key) <= 363);
export const weekdays = z.array(z.number().int().min(0).max(6)).max(7);
export const runSchema = z.object({
  revision: ms,
  root: z.string().uuid(),
  status: z.enum(['active', 'paused', 'left']).default('active'),
  windows: z.array(z.array(ms).length(2).refine(([start, end]) => start <= end)).default([]),
  // [start, end, closing revision] for history arriving after a clock rollback.
  prior: z.array(z.array(ms).length(3).refine(([start, end]) => start < end)).default([]),
  priorExclusions: z.array(z.array(ms).length(3).refine(([start, end]) => start < end)).default([]),
  activationDependency: z.object({ id: z.string().uuid(), revision: ms }).nullish().transform(value => value ?? null),
  since: ms,
  weekdays: weekdays.default([]),
  moves: z.record(index, day).default({}),
  skips: z.record(index, ms).default({}),
  overrides: z.record(index, id).default({}),
  extras: z.record(index, day).default({}),
  extraTemplates: z.record(index, id).default({}),
  libraryId: id.nullish(),
  favorite: z.boolean().default(false),
  remind: z.boolean().default(false),
}).refine(run => [...run.prior, ...run.priorExclusions].every(([, , closed]) => closed <= run.revision) &&
  (!run.activationDependency || run.activationDependency.revision <= run.revision));
export type Run = z.infer<typeof runSchema>;
export function newRun(root: string, now: number, days: number[] = []) {
  return runSchema.parse({ root, revision: now, since: now, weekdays: days });
}
export const changeSchema = z.object({
  userId: id,
  programId: z.string().uuid(),
  action: z.enum([
    'pause',
    'resume',
    'leave',
    'repeat',
    'skip',
    'move',
    'schedule',
    'extra',
    'replace',
    'favorite',
    'remind',
  ]),
  revision: ms.optional(),
  index: slot.optional(),
  day: day.optional().describe('Local calendar day as UTC midnight divided by 86400000'),
  weekdays: weekdays.optional().describe('Sunday 0 through Saturday 6. Empty restores original cadence.'),
  templateId: id.optional(),
  exerciseId: id.optional(),
  replacementId: id.optional(),
  remaining: z.boolean().optional(),
});
// Mirror the kiosk. A later activation permanently supersedes an earlier one,
// including when the later run was subsequently paused. Leave sync records intact.
export function resolveRunWindows(plans: { id: string; createdAtMs: number; run: Run }[]) {
  const events = plans.flatMap(({ run }, index) => {
    const windows = run.windows.filter(([start, end]) => start < end)
      .map(([start, end]) => ({ index, start, end }));
    if (run.status === 'active') windows.push({ index, start: run.since, end: Infinity });
    return windows;
  });
  events.sort((a, b) => a.start - b.start ||
    plans[a.index].createdAtMs - plans[b.index].createdAtMs ||
    plans[b.index].id.localeCompare(plans[a.index].id));
  const runs: Run[] = plans.map(({ run }) => ({
    ...run, windows: [], status: run.status === 'active' ? 'paused' : run.status,
  }));
  events.forEach(({ index, start, end }, n) => {
    const until = Math.min(end, events[n + 1]?.start ?? Infinity);
    if (until === Infinity) runs[index].status = 'active';
    else if (until > start) runs[index].windows.push([start, until]);
  });
  return runs;
}

export function activeAt(run: Run, time: number) {
  return (
    (run.status === 'active' && time >= run.since) ||
    run.windows.some(([start, end]) => time >= start && time < end)
  );
}
// The sync format uses half-open millisecond intervals. End local eligibility
// now, retaining only already observed starts on the far side of a clock skew.
export function closeRun(run: Run, at: number, starts: number[]) {
  const windows = run.windows.filter(([start]) => start < at)
    .map(([start, end]) => [start, Math.min(at, end)]);
  if (run.status === 'active' && run.since < at) windows.push([run.since, at]);
  for (const start of starts) {
    if (activeAt(run, start)) windows.push([start, start + 1]);
  }
  return windows;
}

// An activation supersedes earlier intervals on both engines. Split around
// reserved starts so neither a fast peer nor the local session steals credit.
export function openRun(run: Run, at: number, revision: number, reserved: number[][]): Run {
  const windows = [...run.windows];
  let since = at;
  for (const [start, end] of reserved.sort(([a], [b]) => a - b)) {
    if (start < at || end <= start) continue;
    if (since < start) windows.push([since, start]);
    since = Math.max(since, end);
  }
  return { ...run, status: 'active', windows, since, revision: Math.max(revision, since) };
}
