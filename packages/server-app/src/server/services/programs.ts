import { resolveRunWindows, activeAt, changeSchema, closeRun, newRun, runSchema, weekdays, type Run } from './programRun';
import { stableId } from './programIds';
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
  id: z.string().uuid(),
  createdAtMs: z.number().int().positive().max(8640000000000000),
});
type Program = z.infer<typeof programRecord>;

export const withDays = {
  days: { orderBy: [{ week: 'asc' }, { day: 'asc' }] },
} satisfies Prisma.TrainingProgramInclude;

export function unpackProgram(row: TrainingProgram & { days: TrainingProgramDay[] }): Program {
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

export async function insertProgram(tx: Prisma.TransactionClient, record: Program, syncing = false) {
  const { id, userId, createdAtMs, ...plan } = record;
  const existing = syncing && (await tx.trainingProgram.findUnique({ where: { id } }));
  if (
    existing &&
    (existing.userId !== userId || !plan.run || unpackRun(existing).revision >= plan.run.revision)
  )
    return;
  const run = plan.run ?? newRun(id, createdAtMs, plan.weekdays);
  if (
    Object.keys(run.extraTemplates).some((i) => !(i in run.extras)) ||
    Object.keys(run.extras).some((i) => !(i in run.extraTemplates))
  )
    throw new InvalidProgram('Incomplete extra workout.');
  if (!syncing) await pauseOthers(tx, userId, createdAtMs);
  const ids = [
    ...new Set([...plan.weeks.flat(), ...Object.values(run.overrides), ...Object.values(run.extraTemplates)]),
  ];
  const count = await tx.workoutTemplate.count({
    where: { userId, id: { in: ids }, ...(syncing ? {} : { deletedAt: null, user: { deletedAt: null } }) },
  });
  if (count !== ids.length) throw new InvalidProgram('Choose saved workouts belonging to this lifter.');
  if (existing) return saveRun(tx, id, run);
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
}

export async function createProgram(input: z.infer<typeof programInput>) {
  const record = { ...programInput.parse(input), id: randomUUID(), createdAtMs: Date.now() };
  await prisma.$transaction((tx) => insertProgram(tx, record));
  return (await listPrograms(record.userId)).find((p) => p.id === record.id)!;
}

export async function listPrograms(userId: string) {
  const rows = await prisma.trainingProgram.findMany({
    include: withDays,
    where: { userId, user: { deletedAt: null } },
    orderBy: [{ createdAt: 'desc' }, { id: 'asc' }],
  });
  if (!rows.length) return [];
  const logged = { deletedAtMs: null, OR: [{ userId }, { userId: null, session: { userId } }] };
  const sessions = await prisma.workoutSession.findMany({
    where: {
      deletedAtMs: null,
      startedAt: { gte: rows[rows.length - 1].createdAt },
      completedAt: { not: null },
      templateId: { not: null },
      setLogs: { some: logged },
    },
    orderBy: [{ completedAt: 'asc' }, { id: 'asc' }],
    select: {
      userId: true,
      templateId: true,
      startedAt: true,
      completedAt: true,
      setLogs: {
        where: logged,
        orderBy: { timestamp: 'asc' },
        select: { volumeLb: true, weightLb: true, exercise: { select: { name: true, accessory: true } } },
      },
    },
  });
  const runs = resolveRunWindows(rows.map((row) => ({
    id: row.id, createdAtMs: row.createdAt.getTime(), run: unpackRun(row),
  })));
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
    for (const session of sessions) {
      const slot = history.length;
      const expected =
        session.userId === userId
          ? days[slot]
          : slot < days.length && run.libraryId && !run.overrides[slot]
            ? stableId(stableId('swonal:program:' + session.userId + ':' + run.libraryId) + ':' + (slot + 1))
            : undefined;
      if (activeAt(run, session.startedAt.getTime()) && session.templateId === expected) {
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

function unpackRun(row: TrainingProgram) {
  return row.runJson ? runSchema.parse(JSON.parse(row.runJson)) : newRun(row.id, row.createdAt.getTime());
}
async function saveRun(tx: Prisma.TransactionClient, id: string, run: Run) {
  await tx.trainingProgram.update({
    where: { id },
    data: { runJson: JSON.stringify(run), receivedAt: new Date() },
  });
}
async function pauseOthers(tx: Prisma.TransactionClient, userId: string, now: number, except?: string) {
  for (const row of await tx.trainingProgram.findMany({ where: { userId } })) {
    const run = unpackRun(row);
    if (row.id !== except && run.status === 'active') {
      closeRun(run, Math.max(now, run.revision + 1), 'paused');
      await saveRun(tx, row.id, run);
    }
  }
}

export async function changeProgram(input: unknown) {
  const q = changeSchema.parse(input);
  const plan = (await listPrograms(q.userId)).find((p) => p.id === q.programId);
  if (!plan) throw new InvalidProgram('Program unavailable.');
  const days = plan.weeks.flat();
  const at = q.index ?? plan.completed;
  const action = q.action;
  let id = plan.id;
  await prisma.$transaction(async (tx) => {
    const row = await tx.trainingProgram.findUniqueOrThrow({ where: { id }, include: withDays });
    const run = unpackRun(row);
    if (run.revision !== (q.revision ?? plan.run.revision) || run.revision !== plan.run.revision)
      throw new InvalidProgram('Program changed. Refresh and try again.');
    const now = Math.max(Date.now(), run.revision + 1);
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
      await pauseOthers(tx, plan.userId, now, id);
      if (plan.run.status !== 'active') {
        if (run.status === 'active') closeRun(run, now, 'paused');
        run.since = now;
      }
      run.status = 'active';
    } else if (action === 'pause' || action === 'leave') {
      if (run.status === 'left') throw new InvalidProgram('Already left.');
      closeRun(run, now, action === 'pause' ? 'paused' : 'left');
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
        const n = Object.keys(run.extras).length;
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
