import { z } from 'zod';

const id = z.string().trim().min(1).max(128);
const ms = z.number().int().positive().max(8640000000000000);
const day = z.number().int().min(0).max(365000);
const slot = z.number().int().min(0).max(363);
const index = z.string().regex(/^(0|[1-9]\d{0,2})$/);
export const weekdays = z.array(z.number().int().min(0).max(6)).max(7);
export const runSchema = z.object({
  revision: ms,
  root: z.string().uuid(),
  status: z.enum(['active', 'paused', 'left']).default('active'),
  windows: z.array(z.array(ms).length(2)).default([]),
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
});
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
    const windows = run.windows.map(([start, end]) => ({ index, start, end }));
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
export function closeRun(run: Run, now: number, status: 'paused' | 'left') {
  if (run.status === 'active') run.windows.push([run.since, now]);
  run.status = status;
  run.revision = now;
}
