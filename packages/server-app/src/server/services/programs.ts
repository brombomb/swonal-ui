import { resolveRunWindows, activeAt, changeSchema, closeRun, openRun, newRun, runSchema, weekdays, type Run } from './programRun';
import { stableId, matchesLibrarySlot } from './programIds';
import { isDeepStrictEqual } from 'node:util';
import { randomUUID } from 'node:crypto';
import type { Prisma, TrainingProgram, TrainingProgramDay } from '@prisma/client';
import { z } from 'zod';
import { prisma } from '../db';

const key = z.string().trim().min(1).max(128);
export const programInput = z.object({
  userId: key,
  weekdays: weekdays.optional(),
  name: z.string().trim().min(1).max(100),
  description: z.string().trim().max(2000).optional(),
  level: z.enum(['All levels', 'Beginner', 'Intermediate', 'Advanced']).optional(),
  weeks: z
    .array(z.array(key).min(1).max(7))
    .min(1)
    .max(52)
    .describe('Ordered weeks, each containing 1–7 workout template IDs in training order. Repeats allowed.'),
});
export const programRecord = programInput.extend({
  run: runSchema.nullish(),
  cadence: z.array(z.number().int().min(0).max(6)).max(7).optional(),
  id: z.string().uuid().refine((value) => value === value.toLowerCase()),
  createdAtMs: z.number().int().positive().max(8640000000000000),
});
type Program = z.infer<typeof programRecord>;
export const programDeletionSchema = z.object({
  id: programRecord.shape.id,
  userId: key,
  deletedAtMs: z.number().int().positive().max(8639999999999999),
});
type ProgramDeletion = z.infer<typeof programDeletionSchema>;

export async function isProgramDeleted(tx: Prisma.TransactionClient, id: string, userId: string) {
  return !!await tx.programDeletion.findUnique({ where: { id_userId: { id, userId } } });
}

/** Persist all owner-scoped marks before accepting them, including marks for absent programs. */
export async function applyProgramDeletions(tx: Prisma.TransactionClient, deletions: ProgramDeletion[]) {
  const keyOf = ({ id, userId }: { id: string; userId: string }) => JSON.stringify([id, userId]);
  const unique = new Map<string, ProgramDeletion>();
  for (const deletion of deletions) if (!unique.has(keyOf(deletion))) unique.set(keyOf(deletion), deletion);
  const rows = [...unique.values()];
  let changed = false;
  // Bound queries for large batches against SQLite's parameter limit.
  for (let offset = 0; offset < rows.length; offset += 500) {
    const batch = rows.slice(offset, offset + 500);
    const ids = [...new Set(batch.map(row => row.id))];
    const stored = new Set((await tx.programDeletion.findMany({ where: { id: { in: ids } }, select: { id: true, userId: true } })).map(keyOf));
    const missing = batch.filter(row => !stored.has(keyOf(row)));
    if (missing.length) {
      await tx.programDeletion.createMany({ data: missing });
      changed = true;
    }
    const live = new Set((await tx.trainingProgram.findMany({ where: { id: { in: ids } }, select: { id: true, userId: true } })).map(keyOf));
    for (const deletion of batch) if (live.has(keyOf(deletion))) {
      await removeDeletedProgram(tx, deletion);
      changed = true;
    }
  }
  return changed;
}

/**
 * Deletes one program for good, like the trainer's DELETE route. False when the lifter never had it;
 * repeating a deletion is fine.
 */
export async function deleteProgram(input: { userId: unknown; programId: unknown; revision?: number }) {
  const { userId, id } = programDeletionSchema.pick({ userId: true, id: true })
    .parse({ userId: input.userId, id: input.programId });
  return prisma.$transaction(async tx => {
    if (!(await tx.user.findFirst({ where: { id: userId, deletedAt: null } })))
      throw new InvalidProgram('Unknown lifter.');
    const plan = (await listPrograms(userId, tx)).find(p => p.id === id);
    if (!plan) return isProgramDeleted(tx, id, userId);
    if (input.revision !== undefined && input.revision !== plan.run.revision)
      throw new InvalidProgram('Program changed. Refresh and try again.');
    await applyProgramDeletions(tx, [{ id, userId, deletedAtMs: Date.now() }]);
    return true;
  });
}

async function removeDeletedProgram(tx: Prisma.TransactionClient, { id, userId, deletedAtMs }: ProgramDeletion) {
  const rows = await tx.trainingProgram.findMany({ where: { userId }, orderBy: [{ createdAt: 'desc' }, { id: 'asc' }] });
  // Preserve the other runs' effective windows, including separately started and tied runs.
  // Removing a later activation must never wake an earlier one or steal workout credit.
  const plans = rows.map(row => ({ id: row.id, createdAtMs: row.createdAt.getTime(), run: unpackRun(row) }));
  const effective = resolveRunWindows(plans);
  const deletedIndex = plans.findIndex(plan => plan.id === id);
  const deleted = effective[deletedIndex];
  const windows = [...deleted.windows, ...(deleted.status === 'active' ? [[deleted.since, 8640000000000000]] : [])];
  const remaining = plans.flatMap((plan, i) => {
    if (plan.id === id) return [];
    const run = effective[i];
    const exclusions = run.prior.flatMap(([start, end, closed]) =>
      [...windows, ...deleted.prior.filter(([, , priority]) => priority < closed || (priority === closed && deletedIndex < i))]
        .map(([a, b]) => [Math.max(start, a), Math.min(end, b), closed]).filter(([a, b]) => a < b));
    return [{ plan, effective: {
      ...run,
      activationDependency: run.activationDependency?.id === id ? null : run.activationDependency,
      priorExclusions: retainPrior(run.priorExclusions, exclusions),
    } }];
  });
  for (let i = 0; i < remaining.length; i++) {
    const withoutDeleted = resolveRunWindows(remaining.map(({ plan }) => plan));
    let changed = false;
    for (const [index, item] of remaining.entries()) {
      const { plan, effective: kept } = item;
      if (isDeepStrictEqual(kept, withoutDeleted[index])) continue;
      const run = { ...kept, revision: transitionTime(plan.run, deletedAtMs) };
      await saveRun(tx, plan.id, run);
      // A changed revision is an ordering detail, not another effective-state difference.
      remaining[index] = { plan: { ...plan, run }, effective: run };
      changed = true;
    }
    if (!changed) break;
  }
  await tx.trainingProgram.deleteMany({ where: { id, userId } });
}

export const withDays = {
  days: { orderBy: [{ week: 'asc' }, { day: 'asc' }] },
} satisfies Prisma.TrainingProgramInclude;

export function unpackProgram(row: Omit<TrainingProgram, 'receivedAt'> & { days: TrainingProgramDay[] }): Program {
  const weeks: string[][] = [];
  for (const slot of row.days) (weeks[slot.week - 1] ??= []).push(slot.templateId);
  return programRecord.parse({
    run: row.runJson ? JSON.parse(row.runJson) : undefined,
    id: row.id,
    userId: row.userId,
    name: row.name,
    description: row.description ?? undefined,
    cadence: row.cadence ? JSON.parse(row.cadence) : undefined,
    level: row.level ?? undefined,
    createdAtMs: row.createdAt.getTime(),
    weeks,
  });
}

export class InvalidProgram extends Error {}

// Historical intervals are append-only. Older peers omit them on metadata edits.
export function retainPrior(stored: number[][], incoming: number[][]) {
  const windows = new Map<string, number[]>();
  for (const interval of [...stored, ...incoming]) windows.set(interval.join(','), interval);
  return [...windows.values()];
}

export async function insertProgram(tx: Prisma.TransactionClient, record: Program, syncing = false) {
  const { id, userId, createdAtMs: requestedAt, ...plan } = record;
  if (await isProgramDeleted(tx, id, userId)) throw new InvalidProgram('Program was deleted.');
  const existing = syncing && (await tx.trainingProgram.findUnique({ where: { id }, include: withDays }));
  if (existing && existing.userId !== userId) throw new InvalidProgram('Program belongs to another lifter.');
  if (existing && (!plan.run || unpackRun(existing).revision >= plan.run.revision)) return false;
  // A run update never replaces the stored schedule. Validate against that exact schedule.
  if (existing && JSON.stringify(unpackProgram(existing).weeks) !== JSON.stringify(plan.weeks))
    throw new InvalidProgram('Program schedule changed.');
  // Sync retains the peer's timestamps. Local creation, library enrollment and repeat
  // must use the same instant for closing the prior run and opening the new one.
  const createdAtMs = syncing ? requestedAt : Date.now();
  const initial = plan.run ?? newRun(id, createdAtMs, plan.weekdays);
  const run = syncing ? initial : await transition(tx, userId, id, initial, createdAtMs, 'active');
  validateRun(run);
  const slots = plan.weeks.flat();
  if ([run.moves, run.skips, run.overrides].some((map) => Object.keys(map).some((i) => Number(i) >= slots.length)))
    throw new InvalidProgram('Unknown program slot.');
  if (
    Object.keys(run.extraTemplates).some((i) => !(i in run.extras)) ||
    Object.keys(run.extras).some((i) => !(i in run.extraTemplates))
  )
    throw new InvalidProgram('Incomplete extra workout.');
  const ids = [
    ...new Set([...slots, ...Object.values(run.overrides), ...Object.values(run.extraTemplates)]),
  ];
  const count = await tx.workoutTemplate.count({
    where: { userId, id: { in: ids }, ...(syncing ? {} : { deletedAt: null, user: { deletedAt: null } }) },
  });
  if (count !== ids.length) throw new InvalidProgram('Choose saved workouts belonging to this lifter.');
  if (existing) {
    run.prior = retainPrior(unpackRun(existing).prior, run.prior);
    run.priorExclusions = retainPrior(unpackRun(existing).priorExclusions, run.priorExclusions);
    await saveRun(tx, id, run);
    return true;
  }
  const { weeks, cadence, name, description, level } = plan;
  const metadata = { name, description, level, runJson: JSON.stringify(run) };
  const days = weeks.flatMap((ids, i) =>
    ids.map((templateId, j) => ({ week: i + 1, day: j + 1, templateId })),
  );
  await tx.trainingProgram.create({
    data: {
      id,
      userId,
      ...metadata,
      cadence: cadence?.length ? JSON.stringify(cadence) : null,
      receivedAt: new Date(),
      createdAt: new Date(createdAtMs),
      days: { createMany: { data: days } },
    },
  });
  return true;
}

export async function createProgram(input: z.infer<typeof programInput>) {
  const record = { ...programInput.parse(input), id: randomUUID(), createdAtMs: Date.now() };
  await prisma.$transaction((tx) => insertProgram(tx, record));
  return (await listPrograms(record.userId)).find((p) => p.id === record.id)!;
}

export async function programClock(db: Prisma.TransactionClient) {
  // Work In participants are only known when their sets arrive.
  const rows = await db.trainingProgram.findMany({ select: { id: true, userId: true, createdAt: true, runJson: true } });
  const groups = new Map<string, typeof rows>();
  for (const row of rows) {
    if (!groups.has(row.userId)) groups.set(row.userId, []);
    groups.get(row.userId)!.push(row);
  }
  const clocks: Record<string, number> = {};
  for (const group of groups.values()) {
    const runs = resolveRunWindows(group.map(row => ({
      id: row.id, createdAtMs: row.createdAt.getTime(), run: unpackRun(row),
    })));
    runs.forEach((run, i) => {
      if (run.status === 'active') clocks[group[i].id] = run.revision;
    });
  }
  return JSON.stringify(clocks);
}

export async function listPrograms(userId: string, db: Prisma.TransactionClient = prisma) {
  const rows = await db.trainingProgram.findMany({
    include: withDays,
    where: { userId, user: { deletedAt: null } },
    orderBy: [{ createdAt: 'desc' }, { id: 'asc' }],
  });
  if (!rows.length) return [];
  const runs = resolveRunWindows(rows.map((row) => ({
    id: row.id, createdAtMs: row.createdAt.getTime(), run: unpackRun(row),
  })));
  const logged = participantLogs(userId);
  // A local resume can predate the peer's creation timestamp.
  let earliest = rows[rows.length - 1].createdAt.getTime();
  for (const run of runs) {
    earliest = Math.min(earliest, run.since);
    for (const [start] of run.windows) earliest = Math.min(earliest, start);
    for (const [start] of run.prior) earliest = Math.min(earliest, start);
  }
  const sessions = await db.workoutSession.findMany({
    where: {
      deletedAtMs: null,
      // An explicit run ID can predate every peer timestamp after clock skew.
      OR: [{ startedAt: { gte: new Date(earliest) } }, { programClocks: { not: null } }],
      completedAt: { not: null },
      templateId: { not: null },
      setLogs: { some: logged },
    },
    orderBy: [{ completedAt: 'asc' }, { id: 'asc' }],
    select: {
      userId: true,
      templateId: true,
      startedAt: true,
      programClocks: true,
      completedAt: true,
      setLogs: {
        where: logged,
        orderBy: { timestamp: 'asc' },
        select: { volumeLb: true, weightLb: true, exercise: { select: { name: true, accessory: true } } },
      },
    },
  });
  // A captured map names the active run per lifter, even across clock skew.
  // Only sessions from before the snapshot field use the interval fallback.
  const partnerIds = [...new Set(sessions.map(session => session.userId).filter(id => id !== userId))];
  const partnerTemplates = new Set(partnerIds.length && runs.some(run => run.libraryId)
    ? (await db.workoutTemplate.findMany({ where: { userId: { in: partnerIds } }, select: { id: true } })).map(t => t.id)
    : []);
  const owners = sessions.map(session => {
    const clocks: Record<string, number> | null = JSON.parse(session.programClocks ?? 'null');
    if (clocks !== null) return rows.findIndex(row => Object.hasOwn(clocks, row.id));
    const started = session.startedAt.getTime();
    // Resolved activations supersede rollback history, including when a
    // separate pause left a prior interval extending into the resumed run.
    const active = runs.findIndex(run => activeAt(run, started));
    if (active >= 0) return active;
    let owner = -1;
    let first = Infinity;
    runs.forEach((run, i) => {
      for (const [start, end, closed] of run.prior) {
        if (started >= start && started < end && closed < first &&
          !run.priorExclusions.some(([a, b, revision]) => started >= a && started < b && revision === closed)) {
          first = closed;
          owner = i;
        }
      }
    });
    return owner;
  });
  return rows.map((row, i) => {
    const plan = unpackProgram(row);
    const run = runs[i];
    let index = 0;
    const weeks = plan.weeks.map((w) => w.map((t) => run.overrides[index++] ?? t));
    const days = weeks.flat();
    const history: {
      completedAtMs: number;
      exercises: string[];
      skipped: boolean;
      volumeLb: number;
      seconds: number;
      loads: Record<string, number>;
    }[] = [];
    const consumeSkips = () => {
      while (history.length < days.length && run.skips[history.length]) {
        history.push({
          completedAtMs: run.skips[history.length],
          skipped: true,
          exercises: [],
          volumeLb: 0,
          seconds: 0,
          loads: {},
        });
      }
    };
    consumeSkips();
    for (const [n, session] of sessions.entries()) {
      const slot = history.length;
      const matches = session.userId === userId
        ? session.templateId === days[slot]
        : slot < days.length && run.libraryId && !run.overrides[slot] && matchesLibrarySlot(
          partnerTemplates, stableId('swonal:program:' + session.userId + ':' + run.libraryId), slot + 1, session.templateId);
      if (owners[n] === i && matches) {
        const loads: Record<string, number> = Object.create(null);
        for (const s of session.setLogs)
          if (s.exercise.accessory !== 'BODYWEIGHT')
            loads[s.exercise.name] = Math.max(loads[s.exercise.name] ?? 0, s.weightLb);
        history.push({
          completedAtMs: session.completedAt!.getTime(),
          skipped: false,
          loads,
          seconds: Math.max(
            0,
            Math.floor((session.completedAt!.getTime() - session.startedAt.getTime()) / 1000),
          ),
          volumeLb: session.setLogs.reduce(
            (n, s) => n + (s.exercise.accessory === 'BODYWEIGHT' ? 0 : s.volumeLb),
            0,
          ),
          exercises: [...new Set(session.setLogs.map((s) => s.exercise.name))],
        });
        consumeSkips();
      }
    }
    return { ...plan, weeks, run, completed: history.length, history };
  });
}

function unpackRun(row: Pick<TrainingProgram, 'id' | 'createdAt' | 'runJson'>) {
  return row.runJson ? runSchema.parse(JSON.parse(row.runJson)) : newRun(row.id, row.createdAt.getTime());
}
// Keep previously accepted runs readable. Check new records and each transition
// before persistence, inside the transaction that also changes related templates.
function validateRun(run: Run) {
  if (run.since > run.revision || run.revision >= 8640000000000000 || !runSchema.safeParse(run).success)
    throw new InvalidProgram('Invalid program timeline.');
}

function transitionTime(run: Run, now: number) {
  const next = Math.max(now, run.since, run.revision + 1);
  if (next >= 8640000000000000) throw new InvalidProgram('Program revision limit reached.');
  return next;
}

async function saveRun(tx: Prisma.TransactionClient, id: string, run: Run) {
  validateRun(run);
  await tx.trainingProgram.update({
    where: { id },
    data: { runJson: JSON.stringify(run), receivedAt: new Date() },
  });
}
function participantLogs(userId: string) {
  return { deletedAtMs: null, OR: [{ userId }, { userId: null, session: { userId } }] };
}

async function transition(tx: Prisma.TransactionClient, userId: string, id: string, initial: Run,
  at: number, status: Run['status']): Promise<Run> {
  const rows = await tx.trainingProgram.findMany({ where: { userId } });
  const plans = rows.map(row => ({ id: row.id, createdAtMs: row.createdAt.getTime(), run: unpackRun(row) }));
  const effective = resolveRunWindows(plans);
  // Older peers had no session snapshot. A resume on those peers took effect
  // at the resumed run's next revision, including a future preference edit.
  const resume = status === 'active' && plans.some(plan => plan.id === id);
  const boundary = resume ? transitionTime(initial, at) : at;
  // Work In set ownership can differ from session ownership. Include in-flight
  // sessions as well, since completion can arrive after a pause.
  const sessions = await tx.workoutSession.findMany({
    where: {
      startedAt: { gte: new Date(boundary) }, deletedAtMs: null, templateId: { not: null },
      OR: [{ userId }, { setLogs: { some: participantLogs(userId) } }],
    },
    select: { startedAt: true },
  });
  const starts = [...new Set(sessions.map(s => s.startedAt.getTime()))];
  // Closing the effective winner must settle all superseded raw activations.
  const settle = status === 'active' || plans.some((plan, i) => plan.id === id && effective[i].status === 'active');
  let revision = Math.max(at, initial.revision);
  for (const plan of plans) {
    if (plan.id === id || status === 'active' || (settle && plan.run.status === 'active')) revision = transitionTime(plan.run, revision);
  }
  let target = initial;
  // A session recorded while paused must not become a completion on resume.
  const reserved = starts.map(start => [start, start + 1]);
  for (const [i, plan] of plans.entries()) {
    const run = plan.run;
    const overlaps = status === 'active' && run.windows.some(([start, end]) => start < boundary && boundary < end);
    if ((run.status === 'active' && (settle || plan.id === id)) || overlaps) {
      const current = effective[i];
      // Legacy kiosks only read windows. A separate pause closes at this
      // run's next revision, then a subsequent activation clips the overlap.
      const stop = status !== 'active' && current.status === 'active' && current.since <= at
        ? transitionTime(run, at) : boundary;
      const windows = closeRun(current, stop, starts.filter(start => start >= stop));
      const prior = [...run.prior];
      for (const [start, end] of current.windows) {
        if (end > boundary) prior.push([Math.max(start, boundary), end, revision]);
      }
      // A resume already closed the outgoing window at the incoming start.
      // A higher outgoing revision must never extend ownership past it.
      const end = run.revision + 1;
      if (!resume && current.status === 'active' && end > Math.max(run.since, at))
        prior.push([Math.max(run.since, at), end, revision]);
      const closed: Run = { ...run, windows, prior, status: run.status === 'active' ? 'paused' : run.status, revision,
        activationDependency: status === 'active' && plan.id !== id ? { id, revision } : null };
      if (plan.id === id) target = closed;
      else await saveRun(tx, plan.id, closed);
      for (const window of windows) reserved.push(window);
    } else {
      for (const window of run.windows) reserved.push(window);
    }
  }
  return status === 'active' ? openRun({ ...target, activationDependency: null }, boundary, revision, reserved) : { ...target, status, revision, activationDependency: null };
}

export async function changeProgram(input: unknown) {
  const q = changeSchema.parse(input);
  let id = q.programId;
  await prisma.$transaction(async (tx) => {
    // Progress depends on sessions as well as the run revision; read both in the write transaction.
    const plan = (await listPrograms(q.userId, tx)).find((p) => p.id === q.programId);
    if (!plan) throw new InvalidProgram('Program unavailable.');
    const days = plan.weeks.flat();
    const at = q.index ?? plan.completed;
    const action = q.action;
    const row = await tx.trainingProgram.findUniqueOrThrow({ where: { id }, include: withDays });
    const run = unpackRun(row);
    if (run.revision !== (q.revision ?? plan.run.revision) || run.revision !== plan.run.revision)
      throw new InvalidProgram('Program changed. Refresh and try again.');
    const now = transitionTime(run, Date.now());
    if (action === 'repeat') {
      id = randomUUID();
      await insertProgram(tx, {
        ...unpackProgram(row),
        id,
        createdAtMs: now,
        run: {
          ...newRun(run.root, now, run.weekdays),
          libraryId: run.libraryId,
          favorite: run.favorite,
          remind: run.remind,
        },
      });
      return;
    }
    if (action === 'resume') {
      if (plan.completed === days.length || run.status === 'left')
        throw new InvalidProgram('Repeat this run instead.');
      const resumed = await transition(tx, plan.userId, id, run, Date.now(), 'active');
      await saveRun(tx, id, resumed);
      return;
    } else if (action === 'pause' || action === 'leave') {
      if (run.status === 'left') throw new InvalidProgram('Already left.');
      const stopped = await transition(tx, plan.userId, id, run, Date.now(), action === 'pause' ? 'paused' : 'left');
      await saveRun(tx, id, stopped);
      return;
    } else if (action === 'favorite') run.favorite = !run.favorite;
    else if (action === 'remind') run.remind = !run.remind;
    else {
      if (plan.run.status !== 'active' || at < plan.completed || at >= days.length)
        throw new InvalidProgram('Choose an upcoming workout in the active program.');
      if (action === 'schedule') {
        run.weekdays = [...new Set(q.weekdays ?? [])].sort();
        run.moves = {};
      }
      if (action === 'move') run.moves[at] = changeSchema.shape.day.unwrap().parse(q.day);
      if (action === 'skip') {
        if (at !== plan.completed) throw new InvalidProgram('Only the next workout can be skipped.');
        run.skips[at] = now;
      }
      if (action === 'extra') {
        const template = await tx.workoutTemplate.findFirst({
          where: { id: q.templateId ?? '', userId: q.userId, deletedAt: null },
        });
        if (!template) throw new InvalidProgram('Unknown routine.');
        let n = 0;
        while (n in run.extras || n in run.extraTemplates) n++;
        if (n >= 364) throw new InvalidProgram('Calendar full.');
        run.extras[n] = changeSchema.shape.day.unwrap().parse(q.day);
        // A separate identity prevents an extra workout from completing the next regular slot.
        const copy = await tx.workoutTemplate.create({
          data: {
            userId: q.userId,
            name: template.name,
            description: template.description,
            blocksJson: template.blocksJson,
            archivedAt: new Date(),
            scheduleDays: '[]',
          },
        });
        run.extraTemplates[n] = copy.id;
      }
      if (action === 'replace') {
        const ex = await tx.exercise.findMany({
          where: { id: { in: [q.exerciseId ?? '', q.replacementId ?? ''] }, deletedAt: null },
        });
        const [a, b] = ex;
        if (
          ex.length !== 2 ||
          a.accessory !== b.accessory ||
          a.muscleGroup !== b.muscleGroup ||
          a.sides !== b.sides ||
          a.unilateral !== b.unilateral ||
          a.tracking !== b.tracking ||
          a.place !== b.place
        )
          throw new InvalidProgram(
            'Choose a compatible exercise with matching muscles, equipment and sides.',
          );
        const copies = new Map<string, string>();
        for (let i = at; i < (q.remaining ? days.length : at + 1); i++) {
          const source = days[i];
          if (!copies.has(source)) {
            const tpl = await tx.workoutTemplate.findFirstOrThrow({
              where: { id: source, userId: q.userId, deletedAt: null },
            });
            const blocks = JSON.parse(tpl.blocksJson);
            let changed = false;
            for (const block of blocks)
              for (const item of block.items)
                if (item.exerciseId === q.exerciseId) {
                  changed = true;
                  item.exerciseId = q.replacementId;
                  item.autoWeight = a.accessory !== 'BODYWEIGHT';
                  item.targetWeightLb = 5;
                  if (item.autoWeight) item.programLoadPct ??= 100;
                  item.accessory = ['BAR', 'HANDLES', 'ROPE'].includes(a.accessory) ? a.accessory : null;
                }
            if (!changed) continue;
            const copy = await tx.workoutTemplate.create({
              data: {
                userId: q.userId,
                name: tpl.name,
                description: tpl.description,
                blocksJson: JSON.stringify(blocks),
                archivedAt: new Date(),
                scheduleDays: '[]',
              },
            });
            copies.set(source, copy.id);
          }
          run.overrides[i] = copies.get(source)!;
        }
        if (!copies.size) throw new InvalidProgram('Exercise not found.');
      }
    }
    run.revision = now;
    await saveRun(tx, id, run);
  });
  return (await listPrograms(q.userId)).find((p) => p.id === id)!;
}
