import { randomUUID } from 'node:crypto';
import { newRun, runSchema, weekdays } from './programRun';
import { changeProgram } from './programs';
import { programMode } from '../../programModes';
import { isDeepStrictEqual } from 'node:util';
import { librarySlotId, stableId } from './programIds';
import { z } from 'zod';
import { prisma } from '../db';
import { readProgramLibrary } from './programLibrary';
import { insertProgram, InvalidProgram, isProgramDeleted, listPrograms, programRecord } from './programs';

const summary = z.object({
  id: z.string(),
  name: z.string(),
  description: z.string(),
  level: programRecord.shape.level,
  weeks: z.number().int().min(1).max(52),
  workouts: z.number().int(),
  workoutsPerWeek: z.number().int().min(1).max(7),
});
const schedule = z.array(
  z.object({
    number: z.number().int().positive(),
    week: z.number().int().positive(),
    day: z.number().int().positive(),
    cadence: z.string().nullish(),
    title: z.string(),
    workoutId: z.string().min(1),
  }),
);
const sets = z.array(
  z.object({
    position: z.number().int(),
    block: z.number().nullable(),
    movement: z.string(),
    exerciseId: z.string().nullable(),
    matchMethod: z.string().nullable(),
    reps: z.number().int().min(1).max(500).nullable(),
    seconds: z.number().int().min(1).max(3600).nullable(),
    side: z.string().nullish(),
    note: z.string().nullish(),
    sourceRound: z.number().nullish(),
    repetition: z.number().nullish(),
    repetitionTotal: z.number().nullish(),
    practice: z.number().nullish(),
    warmUp: z.number().nullable(),
    modes: z.string().nullish(),
    weightPercentage: z.number().min(1).max(100).nullish(),
  }),
);

type SetTarget = {
  reps: number;
  seconds: number | null;
  mode: string;
  modifierPct: number;
  programLoadPct?: number;
  sourceSet?: string;
  restSeconds?: number;
  note?: string;
};

type Block = {
  blockType: 'WARMUP' | 'STRAIGHT_SET';
  restSeconds: number;
  items: Array<{
    setTargets?: SetTarget[];
    note?: string;
    sourceSet?: string;
    exerciseId: string;
    sets: number;
    targetReps: number;
    targetSeconds: number | null;
    mode: string;
    modifierPct: number;
    targetWeightLb: number;
    autoWeight: boolean;
    programLoadPct?: number;
    accessory: string | null;
    /** 'left' or 'right' from the library row; display only. */
    programSide?: 'left' | 'right';
  }>;
};

// A routine rests after every item, but a library rest follows only the last one.
function splitTrailingRests(blocks: Block[]) {
  return blocks.flatMap((b) =>
    !b.restSeconds || b.items.length < 2
      ? [b]
      : [{ ...b, restSeconds: 0, items: b.items.slice(0, -1) }, { ...b, items: b.items.slice(-1) }],
  );
}

export function libraryBlocks(input: unknown, accessories: Map<string, string>) {
  return splitTrailingRests(groupedLibraryBlocks(input, accessories));
}

function programSide(raw: string | null | undefined) {
  const side = raw?.trim().toLowerCase();
  return side === 'left' || side === 'right' ? side : undefined;
}

// Blocks as generated before items kept their row's side, serialized as a slot stores them.
function withoutRowSides(blocks: Block[]): Block[] {
  return JSON.parse(JSON.stringify(blocks, (key, value) => (key === 'programSide' ? undefined : value)));
}

// [json] with the row sides of [blocks] added, and everything else as stored (the kiosk's nulls and perSide
// included). Null when there is none to add, or the two differ by more than that (edited).
function withRowSides(json: string, blocks: Block[]): string | null {
  // Absent, null and the kiosk's perSide false all mean what the generator writes by leaving it out.
  const plain = (value: unknown) =>
    JSON.parse(JSON.stringify(value, (key, v) =>
      v === null || key === 'programSide' || (key === 'perSide' && v === false) ? undefined : v));
  const stored: Block[] = JSON.parse(json);
  if (!isDeepStrictEqual(plain(stored), plain(blocks))) return null;
  let added = false;
  stored.forEach((block, b) =>
    block.items.forEach((item, i) => {
      const side = blocks[b].items[i].programSide;
      if (!side || item.programSide) return;
      item.programSide = side;
      added = true;
    }),
  );
  return added ? JSON.stringify(stored) : null;
}

function target(item: Block['items'][number]): SetTarget {
  const { targetReps: reps, targetSeconds: seconds, mode, modifierPct, programLoadPct, sourceSet, note } = item;
  return { reps, seconds, mode, modifierPct, programLoadPct, sourceSet, note };
}

function groupedLibraryBlocks(input: unknown, accessories: Map<string, string>, compact = true) {
  let previous: z.infer<typeof sets>[number] | undefined;
  const rows = sets.parse(input);
  const blocks: Block[] = [];
  let group: number | null = null;
  for (const [index, row] of rows.entries()) {
    if (row.position !== index + 1) throw new InvalidProgram('Incomplete workout.');
    const last = blocks[blocks.length - 1];
    if (row.matchMethod === 'rest') {
      if (!last || !row.seconds)
        throw new InvalidProgram('Invalid rest.');
      last.restSeconds += row.seconds;
      continue;
    }
    const accessory = row.exerciseId && accessories.get(row.exerciseId);
    if (!row.exerciseId || !accessory) throw new InvalidProgram('Missing exercise: ' + row.movement);
    if (!row.reps && !row.seconds) throw new InvalidProgram('Missing workout target.');
    const cable = accessory !== 'BODYWEIGHT';
    const item: Block['items'][number] = {
      exerciseId: row.exerciseId,
      sets: 1,
      note: row.note ?? undefined,
      targetReps: row.reps ?? 1,
      targetSeconds: row.seconds,
      sourceSet:
        [
          row.block != null ? 'Block ' + row.block : null,
          row.sourceRound != null ? 'Round ' + row.sourceRound : null,
          row.repetition != null
            ? 'Set ' + row.repetition + '/' + (row.repetitionTotal ?? row.repetition)
            : null,
          row.practice ? 'Practice' : null,
          row.modes?.includes('dropSet') ? 'Drop Set (V1 Burnout)' : null,
        ]
          .filter(Boolean)
          .join(' · ') || undefined,
      ...programMode(cable ? row.modes : null),
      targetWeightLb: 5,
      autoWeight: cable,
      programLoadPct: cable ? (row.weightPercentage ?? (row.warmUp === 1 ? 60 : 100)) : undefined,
      accessory: ['HANDLES', 'BAR', 'ROPE'].includes(accessory) ? accessory : null,
      programSide: programSide(row.side),
    };
    const blockType = row.warmUp === 1 ? 'WARMUP' : 'STRAIGHT_SET';
    const prior = last?.items[last.items.length - 1];
    const sameBlock = group === row.block && last?.blockType === blockType;
    if (compact && sameBlock && prior && prior.exerciseId === item.exerciseId && prior.sets < 100 &&
        previous?.side === row.side && previous?.sourceRound === row.sourceRound &&
        previous?.movement === row.movement && (prior.targetSeconds == null) === (item.targetSeconds == null)) {
      const targets = prior.setTargets ??= [target(prior)];
      targets[targets.length - 1].restSeconds = last.restSeconds;
      targets.push(target(item));
      prior.sets = targets.length;
      delete prior.note;
      last.restSeconds = 0;
    } else if (last && last.restSeconds === 0 && sameBlock)
      last.items.push(item);
    else blocks.push({ blockType, restSeconds: 0, items: [item] });
    previous = row;
    group = row.block;
  }
  if (!blocks.length) throw new InvalidProgram('Workout sets are unavailable.');
  return blocks;
}

export const libraryInput = z.object({
  userId: z.string().trim().min(1).max(120),
  weekdays: weekdays.optional(),
  libraryId: z.string().min(1).max(128),
});

export async function enrollLibraryProgram(input: unknown) {
  const { userId, libraryId, weekdays: preferred } = libraryInput.parse(input);
  const id = stableId('swonal:program:' + userId + ':' + libraryId);
  const lookup = async () => (await listPrograms(userId)).find((p) => p.id === id || p.run.root === id);
  const existing = await lookup();
  if (existing)
    return existing.run.status === 'paused' && existing.completed < existing.weeks.flat().length
      ? changeProgram({ userId, programId: existing.id, action: 'resume' })
      : existing;
  const source = z
    .array(summary)
    .parse(await readProgramLibrary())
    .find((p) => p.id === libraryId);
  if (!source) throw new InvalidProgram('Program unavailable.');
  const days = schedule.parse(await readProgramLibrary(libraryId));
  if (days.length !== source.workouts || days.length !== source.weeks * source.workoutsPerWeek)
    throw new InvalidProgram('Incomplete schedule.');
  const exercises = await prisma.exercise.findMany({
    where: { deletedAt: null },
    select: { id: true, accessory: true },
  });
  const accessories = new Map(exercises.map((e) => [e.id, e.accessory]));
  const workouts = new Map<string, Block[]>();
  for (const { workoutId } of days) {
    if (!workouts.has(workoutId))
      workouts.set(workoutId, libraryBlocks(await readProgramLibrary(undefined, workoutId), accessories));
  }
  const createdAt = new Date();
  const templates = days.map((d) => ({
    id: librarySlotId(id, d.number),
    userId,
    createdAt,
    archivedAt: createdAt,
    description: source.name,
    name: ('W' + d.week + ' D' + d.day + ' · ' + d.title).slice(0, 120),
    blocksJson: JSON.stringify(workouts.get(d.workoutId)),
    scheduleDays: '[]',
  }));
  const weekdays =
    days[0].cadence
      ?.split(',')
      .map(Number)
      .sort((a, b) => a - b) ?? [];
  const cadence = weekdays.map((day) => day - weekdays[0]);
  const ids = [
    ...new Set(
      [...workouts.values()].flatMap((blocks) => blocks.flatMap((b) => b.items.map((it) => it.exerciseId))),
    ),
  ];
  await prisma.$transaction(async (tx) => {
    const existing = await tx.trainingProgram.findMany({ where: { userId }, select: { id: true, runJson: true } });
    if (existing.some(plan => plan.id === id || (plan.runJson && runSchema.parse(JSON.parse(plan.runJson)).root === id))) return;
    if (!(await tx.user.findFirst({ where: { id: userId, deletedAt: null } })))
      throw new InvalidProgram('Unknown lifter.');
    if ((await tx.exercise.count({ where: { id: { in: ids }, deletedAt: null } })) !== ids.length)
      throw new InvalidProgram('Exercise unavailable.');
    // A deleted run's routines survive. Reuse live slots and make any deleted slot under the next
    // deterministic ID exactly as the kiosk does. Create a fresh run rather than reusing its mark.
    const planId = await isProgramDeleted(tx, id, userId) ? randomUUID() : id;
    const chosen: string[] = [];
    const missing: typeof templates = [];
    for (const [index, template] of templates.entries()) {
      for (let replacement = 0; ; replacement++) {
        const slotId = librarySlotId(id, days[index].number, replacement);
        const saved = await tx.workoutTemplate.findUnique({ where: { id: slotId }, select: { userId: true, deletedAt: true } });
        if (saved && (saved.userId !== userId || saved.deletedAt !== null)) continue;
        chosen.push(slotId);
        if (!saved) missing.push({ ...template, id: slotId });
        break;
      }
    }
    if (missing.length) await tx.workoutTemplate.createMany({ data: missing });
    const weeks = Array.from({ length: source.weeks }, (_, i) =>
      chosen.filter((_, j) => days[j].week === i + 1));
    await insertProgram(tx, programRecord.parse({
      ...source,
      run: { ...newRun(id, createdAt.getTime(), preferred), libraryId },
      cadence,
      id: planId,
      userId,
      createdAtMs: createdAt.getTime(),
      weeks,
    }));
  });
  return (await lookup())!;
}

// Refresh only untouched archived slots from the previous generator. IDs and history stay intact.
export async function upgradeLibrarySlots() {
  const plans = await prisma.trainingProgram.findMany({ include: { days: true } });
  if (!plans.length) return;
  const catalog = z.array(summary).parse(await readProgramLibrary());
  if (!catalog.length) return;
  const exercises = await prisma.exercise.findMany({
    where: { deletedAt: null },
    select: { id: true, accessory: true },
  });
  const gear = new Map(exercises.map((e) => [e.id, e.accessory]));
  // A workout that can't be read or converted (a deleted exercise, say) keeps its saved slots; the rest go on.
  let skipped = 0;
  for (const plan of plans) {
    const source = catalog.find((s) => stableId('swonal:program:' + plan.userId + ':' + s.id) === plan.id);
    if (!source) continue;
    const slots = await prisma.workoutTemplate.findMany({
      where: {
        id: { in: plan.days.map((d) => d.templateId) },
        userId: plan.userId,
        deletedAt: null,
        archivedAt: { not: null },
      },
      select: { id: true, blocksJson: true },
    });
    let days: z.infer<typeof schedule>;
    try {
      days = schedule.parse(await readProgramLibrary(source.id));
    } catch {
      skipped += slots.length;
      continue;
    }
    for (const day of days) {
      const id = stableId(plan.id + ':' + day.number);
      const old = slots.find((t) => t.id === id);
      if (!old) continue;
      try {
        // Android serializes absent optional fields as null. Compare equivalent
        // prescriptions without changing the stored value used by the write guard.
        const saved: Block[] = JSON.parse(old.blocksJson, (key, value) =>
          value === null && (['sourceSet','programLoadPct','setTargets','note','programSide'].includes(key)) ? undefined : value,
        );
        const rows = await readProgramLibrary(undefined, day.workoutId);
        const blocks = libraryBlocks(rows, gear);
        if (isDeepStrictEqual(saved, JSON.parse(JSON.stringify(blocks)))) continue;
        const write = (blocksJson: string) =>
          prisma.workoutTemplate.updateMany({
            where: {
              id,
              userId: plan.userId,
              blocksJson: old.blocksJson,
              archivedAt: { not: null },
              deletedAt: null,
            },
            data: { blocksJson },
          });
        const sided = withRowSides(old.blocksJson, blocks);
        if (sided) {
          await write(sided);
          continue;
        }
        if (saved.some((b) => b.items.some((item) => item.setTargets))) continue;
        const grouped = withoutRowSides(groupedLibraryBlocks(rows, gear, false));
        const legacy = grouped.map((b) => ({
          ...b,
          items: b.items.map(({ sourceSet, autoWeight, programLoadPct, ...i }) => ({
            ...i,
            mode: 'standard',
            modifierPct: 0,
          })),
        }));
        const androidLegacy = legacy.map((b) => ({
          ...b,
          items: b.items.map((i) => ({ ...i, autoWeight: false })),
        }));
        const prior = JSON.parse(
          JSON.stringify(grouped, (key, value) => (key === 'sourceSet' ? undefined : value)),
        );
        if (
          !isDeepStrictEqual(saved, JSON.parse(JSON.stringify(splitTrailingRests(grouped)))) &&
          !isDeepStrictEqual(saved, JSON.parse(JSON.stringify(grouped))) &&
          !isDeepStrictEqual(saved, prior) &&
          !isDeepStrictEqual(saved, JSON.parse(JSON.stringify(legacy))) &&
          !isDeepStrictEqual(saved, JSON.parse(JSON.stringify(androidLegacy)))
        )
          continue;
        await write(JSON.stringify(blocks));
      } catch {
        skipped++;
      }
    }
  }
  if (skipped) console.warn(`[programs] Could not refresh ${skipped} library workout(s). Keeping saved templates.`);
}

export async function standaloneWorkout(input: unknown) {
  const { userId, workoutId } = z.object({
    userId: z.string().min(1).max(128), workoutId: z.string().min(1).max(128),
  }).parse(input);
  const { programWorkouts } = await import('./programImport');
  const workout = programWorkouts().find((w) => w.id === workoutId);
  if (!workout) throw new InvalidProgram('Workout unavailable.');
  for (const plan of await listPrograms(userId)) {
    const next = plan.weeks.flat()[plan.completed];
    if (!next || plan.run.status !== 'active' || !plan.run.libraryId || plan.run.overrides[plan.completed]) continue;
    const days = schedule.parse(await readProgramLibrary(plan.run.libraryId));
    if (days[plan.completed]?.workoutId !== workoutId) continue;
    const tpl = await prisma.workoutTemplate.findFirst({ where: { id: next, userId, deletedAt: null } });
    if (!tpl) throw new InvalidProgram('Scheduled workout unavailable.');
    return { ...tpl, blocks: JSON.parse(tpl.blocksJson), scheduleDays: JSON.parse(tpl.scheduleDays || '[]') };
  }
  const id = stableId('swonal:workout:' + userId + ':' + workoutId);
  const exercises = await prisma.exercise.findMany({
    where: { deletedAt: null }, select: { id: true, accessory: true },
  });
  const blocks = libraryBlocks(await readProgramLibrary(undefined, workoutId),
    new Map(exercises.map((e) => [e.id, e.accessory])));
  const tpl = await prisma.$transaction(async tx => {
    if (!(await tx.user.findFirst({ where: { id: userId, deletedAt: null } })))
      throw new InvalidProgram('Unknown lifter.');
    for (let replacement = 0; ; replacement++) {
      const slotId = replacement === 0 ? id : stableId(`${id}:${replacement}`);
      const saved = await tx.workoutTemplate.findUnique({ where: { id: slotId } });
      if (saved && (saved.userId !== userId || saved.deletedAt)) continue;
      if (saved) return saved;
      return tx.workoutTemplate.create({ data: {
        id: slotId, userId, name: String(workout.title).slice(0, 120), description: String(workout.programs).slice(0, 2000),
        archivedAt: new Date(), blocksJson: JSON.stringify(blocks), scheduleDays: '[]',
      } });
    }
  });
  return { ...tpl, blocks: JSON.parse(tpl.blocksJson), scheduleDays: JSON.parse(tpl.scheduleDays || '[]') };
}
