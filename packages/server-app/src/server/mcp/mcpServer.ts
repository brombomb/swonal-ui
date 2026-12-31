import { createLibraryProgram, libraryProgramInput } from '../services/createLibraryProgram';
import { changeSchema } from '../services/programRun';
import { changeProgram } from '../services/programs';
import { enrollLibraryProgram, libraryInput } from '../services/libraryEnrollment';
import { readProgramLibrary } from '../services/programLibrary';
import { createProgram, listPrograms, programInput } from '../services/programs';
import { requiresProgramTargetsJson, PROGRAM_TARGETS_TRAINER_NOTICE } from '../../routineCompatibility';
import { McpServer, ResourceTemplate } from '@modelcontextprotocol/sdk/server/mcp.js';
import { z } from 'zod';
import { AccessorySchema } from '../accessories';
import {
  ARCHIVED_FILTERS,
  countPlannedSets,
  listWorkoutTemplates,
  ROUTINE_SORTS,
  setTemplateArchived,
} from '../services/routineList';
import { prisma } from '../db';
import {
  getWorkoutHistory,
  WORKOUT_HISTORY_TOOL_DESCRIPTION,
  WorkoutHistoryArgsSchema,
} from '../services/workoutHistory';
import { formatWeight, toCanonicalLb, WeightUnit } from '../utils/units';
import { isBarMove, Place, PLACES, Sides, SIDES, toApiExerciseRow, Tracking, TRACKING } from '../utils/exerciseFields';
import {
  createExercise,
  CreateExerciseSchema,
  updateExercise,
  UpdateExerciseSchema,
} from '../services/exerciseWrites';
import {
  CREATE_EXERCISE_DESCRIPTION,
  CreateExerciseToolSchema,
  defaultAccessoryFor,
  UPDATE_EXERCISE_DESCRIPTION,
  UpdateExerciseToolSchema,
} from './exerciseTools';
import {
  LIST_EXERCISES_DESCRIPTION,
  PER_SIDE_DESCRIPTION,
  SIDES_FILTER_DESCRIPTION,
  SIDES_TOOL_NOTE,
  TARGET_REPS_DESCRIPTION,
} from './exerciseSides';
import { QueuedWorkoutPayload, sessionCoordinator } from '../services/sessionState';
import { invalidateRuntimeSettingsCache } from '../services/runtimeSettings';
import { configuredApiToken } from '../services/authService';
import { assertExercisesExist } from '../services/exerciseValidation';
import { LIVE_SESSION, LIVE_SET, liveRecords } from '../services/historyEdits';
import { LIVE_OWNER } from '../services/lifterRows';
import {
  ITEM_ACCESSORY_DESCRIPTION,
  MODE_FIELD_DESCRIPTION,
  MODIFIER_PCT_DESCRIPTION,
  PER_ARM_READ_NOTE,
  RESISTANCE_MODES,
  resistanceModesDocument,
  RETURNED_WEIGHTS_NOTE,
  STORED_WEIGHT_UNIT,
  TARGET_WEIGHT_DESCRIPTION,
  WEIGHT_UNIT_DESCRIPTION,
} from './resistanceModes';
import { COMPOSITE_MODES } from '../modeCombos';
import { ThemeLibrary } from '../themes/themeLibrary';
import { COACH_SCRIPT_GUIDE } from './coachScriptGuide';
import { registerThemeTools } from './themeTools';

const percentage = z.number().min(1).max(100).nullish();
const setTarget = z.strictObject({
  reps: z.number().int().min(1).max(500).nullish(),
  seconds: z.number().int().min(1).max(3600).nullish(),
  mode: z.enum([...RESISTANCE_MODES, ...COMPOSITE_MODES]).nullish(),
  modifierPct: z.number().int().min(0).max(100).nullish(),
  // Enrollment can combine several consecutive rest rows into one set target.
  restSeconds: z.number().int().min(0).max(3600000).nullish(),
  programLoadPct: percentage,
  sourceSet: z.string().max(160).nullish(),
  note: z.string().max(500).nullish(),
});

const line = (max: number, when: string) => z.string().max(max).nullish().describe(when);
const coachLines = z.object({
  setup: line(400, 'As the set comes up, before the weight goes on. Usually only a group\'s first set.'),
  go: line(200, 'As the weight goes on: the movement and reps, never the weight.'),
  feel: line(300, 'Two reps in: one thing to feel. Usually only a move\'s first set.'),
  next: line(400, 'At two reps left, so start it with "Two more": what comes after this set.'),
});
const coachDay = z.object({
  date: z.string().regex(/^\d{4}-\d{2}-\d{2}$/).nullish().describe('YYYY-MM-DD; left out: any day without its own entry.'),
  intro: z.array(z.string().max(600)).max(6).nullish().describe('The welcome: the workout, its goal, the equipment. The first setup time starts after it.'),
  fact: line(800, 'Said in the longest setup time, on this date only.'),
  spareFact: line(800, 'Said instead when the workout is done on another day.'),
  finish: z.array(z.string().max(600)).max(4).nullish().describe('After the last set.'),
});

export const WorkoutItemSchema = z.object({
  coach: z.array(coachLines).max(100).nullish().describe('What the kiosk\'s spoken coach says, one entry per set in order.'),
  setTargets: z.array(setTarget).min(1).max(100).nullish().describe('One override per set, in order.'),
  note: z.string().max(500).nullish(),
  exerciseId: z.string().uuid(),
  sets: z.number().int().min(1).max(100),
  targetReps: z.number().int().min(1).max(500).describe(TARGET_REPS_DESCRIPTION),
  targetSeconds: z.number().int().min(1).max(3600).nullish(),
  sourceSet: z.string().max(160).nullish(),
  programLoadPct: percentage,
  mode: z.enum([...RESISTANCE_MODES, ...COMPOSITE_MODES]).default('standard').describe(MODE_FIELD_DESCRIPTION),
  modifierPct: z.number().int().min(0).max(100).default(0).describe(MODIFIER_PCT_DESCRIPTION),
  targetWeightLb: z.number().positive().describe(TARGET_WEIGHT_DESCRIPTION),
  // Per-item attachment; null/absent = the lifter's default, else the exercise's own. Case and
  // surrounding spaces are ignored (" rope " -> ROPE), as in normalizeAccessory; unknown values are dropped.
  accessory: z
    .preprocess(
      (v) => (typeof v === 'string' ? v.trim().toUpperCase() : v),
      z.enum(['HANDLES', 'BAR', 'ROPE']).nullish()
    )
    .catch(null)
    .describe(ITEM_ACCESSORY_DESCRIPTION),
  // Kiosk "AUTO" starting weight (Auto-Adjust Weights); kept so web edits don't turn AUTO steps into fixed weights.
  autoWeight: z.boolean().optional().catch(undefined),
  // Per-side steps: null/absent = follow the exercise's sides (one-side moves run both sides).
  perSide: z.boolean().nullish().catch(undefined).describe(PER_SIDE_DESCRIPTION),
}).refine(item => !item.setTargets || item.setTargets.length === item.sets, 'Provide exactly one target per set.')
  .refine(item => item.autoWeight || (item.programLoadPct == null && !item.setTargets?.some(t => t.programLoadPct != null)),
    'Program load percentages require AUTO weight.');

export const WorkoutBlockSchema = z.object({
  blockType: z.enum(['WARMUP', 'STRAIGHT_SET', 'SUPERSET', 'CIRCUIT']),
  restSeconds: z.number().int().min(0).max(3600000).default(60),
  setupSeconds: z.number().int().min(0).max(600).nullish()
    .describe('Time to change equipment before this block\'s first set. Replaces the rest after the block before; restSeconds stays between this block\'s own sets, so a superset can rest 30 seconds inside and take 90 to set up. 0 or null: no setup time.'),
  coachDays: z.array(coachDay).max(60).nullish().describe('First block only: the spoken welcome, fun fact and finish, by date.'),
  items: z.array(WorkoutItemSchema).min(1),
});

export type WorkoutBlockInput = z.infer<typeof WorkoutBlockSchema>;

/** Appended to the tools that take workout blocks, so agents see the mode rules without reading the resource. */
const WORKOUT_ITEM_TOOL_NOTE =
  'Each item: targetWeightLb is the base weight per arm (what each cable pulls; Smart Bar moves show twice it as the bar total, so send half of a bar total), in the call\'s unit (left out: the lifter\'s own setting, so send unit LB for pounds). mode defaults to standard (constant weight); ' +
  'eccentric adds modifierPct % on the lowering half, chains adds up to modifierPct % by full extension, smart_flex adds up to modifierPct % at the strongest point; ' +
  'spotter and burnout are motor-firmware assists that ignore modifierPct; one of them can be added to eccentric, chains or smart_flex (e.g. chains+burnout, modifierPct as for chains). Set modifierPct (e.g. 20-25) for eccentric/chains/smart_flex, since 0 adds nothing; ' +
  'effective max 60 for eccentric/smart_flex, 100 for chains. The heaviest point is targetWeightLb x (1 + modifierPct/100) and must fit under the Tonal\'s maximum. ' +
  'Read resource swonal://modes for details. ' +
  'setupSeconds, coach and coachDays are the time to change equipment and the script the kiosk\'s coach speaks: when you send back blocks you read, keep them. Before you write a script, call get_coach_script_guide.';

type McpToolTextResult = {
  content: Array<{ type: 'text'; text: string }>;
  isError?: boolean;
};

/**
 * Strongly-typed wrapper around McpServer.registerTool that prevents TypeScript's
 * Zod v3/v4 compat union generics from causing exponential type instantiation.
 */
function registerZodTool<S extends z.ZodObject<z.ZodRawShape>>(
  server: McpServer,
  name: string,
  config: {
    title: string;
    description: string;
    schema: S;
  },
  handler: (args: z.infer<S>) => Promise<McpToolTextResult>
): void {
  const registerRaw = server.registerTool.bind(server) as (
    toolName: string,
    toolConfig: {
      title?: string;
      description?: string;
      inputSchema?: z.ZodRawShape;
    },
    cb: (args: Record<string, unknown>) => Promise<McpToolTextResult>
  ) => unknown;

  registerRaw(
    name,
    {
      title: config.title,
      description: config.description,
      inputSchema: config.schema.shape,
    },
    async (rawArgs) => {
      const parsed = config.schema.parse(rawArgs);
      return handler(parsed);
    }
  );
}

function normalizeBlocksToCanonicalLb(
  blocks: WorkoutBlockInput[],
  unit: WeightUnit
): WorkoutBlockInput[] {
  return blocks.map((block) => ({
    ...block,
    items: block.items.map((item) => ({
      ...item,
      targetWeightLb: toCanonicalLb(item.targetWeightLb, unit, true),
    })),
  }));
}

export async function getExercisesCatalog(filters?: {
  muscleGroup?: string;
  accessory?: string;
  unilateral?: boolean;
  /** Effective sides (a row with none stored follows unilateral), so filtered after mapping. */
  sides?: Sides;
  /** Effective place and tracking (none stored = tonal / reps), filtered after mapping too. */
  place?: Place;
  tracking?: Tracking;
}) {
  const rows = await prisma.exercise.findMany({
    where: {
      deletedAt: null,
      ...(filters?.muscleGroup ? { muscleGroup: filters.muscleGroup } : {}),
      ...(filters?.accessory ? { accessory: filters.accessory } : {}),
      ...(filters?.unilateral !== undefined ? { unilateral: filters.unilateral } : {}),
    },
    orderBy: [{ muscleGroup: 'asc' }, { name: 'asc' }],
  });
  return rows
    .map(toApiExerciseRow)
    .filter(
      (e) =>
        (!filters?.sides || e.sides === filters.sides) &&
        (!filters?.place || e.place === filters.place) &&
        (!filters?.tracking || e.tracking === filters.tracking)
    );
}

/** A tool's arguments refused by the REST schema, as one readable line (the MCP error text). */
function parseToolArgs<T>(schema: z.ZodType<T>, args: unknown): T {
  const parsed = schema.safeParse(args);
  if (parsed.success) return parsed.data;
  throw new Error(
    parsed.error.issues.map((i) => (i.path.length > 0 ? `${i.path.join('.')}: ${i.message}` : i.message)).join('; ')
  );
}

export async function getUserProfileAndPrs(userId: string) {
  const user = await prisma.user.findFirst({
    where: { id: userId, deletedAt: null },
    include: {
      sessions: {
        where: LIVE_SESSION,
        orderBy: { startedAt: 'desc' },
        take: 10,
      },
    },
  });
  if (!user) {
    throw new Error(`User not found: ${userId}`);
  }
  const unit = (user.weightUnit === 'KG' ? 'KG' : 'LB') as WeightUnit;
  const recentTotalVolumeLb = user.sessions.reduce((acc, s) => acc + s.totalVolume, 0);
  // From live sets, so a set or workout deleted in History stops counting (the stored record only goes up).
  const personalRecords = await liveRecords(prisma, user.id);

  return {
    user: {
      id: user.id,
      name: user.name,
      weightUnit: unit,
      themeMode: user.themeMode,
      accentColor: user.accentColor,
      preferredMusicProvider: user.preferredMusicProvider,
    },
    personalRecords: personalRecords.map((pr) => ({
      exerciseId: pr.exerciseId,
      exerciseName: pr.exercise.name,
      muscleGroup: pr.exercise.muscleGroup,
      ...(isBarMove(pr.exercise) ? { barMove: true } : {}),
      maxWeightLb: pr.maxWeightLb,
      oneRepMaxEstLb: pr.oneRepMaxEst,
      displayUnit: unit,
      displayMaxWeight: formatWeight(pr.maxWeightLb, unit),
      displayOneRepMaxEst: formatWeight(pr.oneRepMaxEst, unit),
      updatedAt: pr.updatedAt,
    })),
    recentVolumeSummary: {
      sessionCount: user.sessions.length,
      totalVolumeLb: Math.round(recentTotalVolumeLb * 10) / 10,
      displayVolume: formatWeight(recentTotalVolumeLb, unit, true),
      displayUnit: unit,
    },
  };
}

export async function getUserWorkouts(userId: string) {
  // Archived routines are left out (list_workout_templates with archived "only" lists them).
  const templates = await prisma.workoutTemplate.findMany({
    where: { userId, deletedAt: null, archivedAt: null, ...LIVE_OWNER },
    orderBy: { createdAt: 'desc' },
  });
  const archivedTemplateCount = await prisma.workoutTemplate.count({
    where: { userId, deletedAt: null, archivedAt: { not: null }, ...LIVE_OWNER },
  });
  const sessions = await prisma.workoutSession.findMany({
    where: { userId, ...LIVE_SESSION },
    orderBy: { startedAt: 'desc' },
    take: 15,
    include: {
      setLogs: {
        where: { deletedAtMs: null },
        include: { exercise: { select: { name: true, muscleGroup: true } } },
        orderBy: { timestamp: 'asc' },
      },
    },
  });

  return {
    templates: templates.map((t) => ({
      ...t,
      unit: STORED_WEIGHT_UNIT,
      blocks: (() => {
        try {
          const parsed = JSON.parse(t.blocksJson);
          return Array.isArray(parsed) ? parsed : [];
        } catch {
          return [];
        }
      })(),
    })),
    archivedTemplateCount,
    sessions,
  };
}

export async function getUserStrengthHistory(params: {
  userId: string;
  exerciseId: string;
  limit?: number;
  unit?: WeightUnit;
}) {
  const user = await prisma.user.findFirst({ where: { id: params.userId, deletedAt: null } });
  if (!user) throw new Error(`User not found: ${params.userId}`);
  const effectiveUnit: WeightUnit =
    params.unit ?? (user.weightUnit === 'KG' ? 'KG' : 'LB');

  // From live sets, like the recent logs (the stored record only goes up, so it can't follow a delete).
  const [live] = await liveRecords(prisma, params.userId, [params.exerciseId]);
  const pr = live
    ? {
        id: live.id,
        userId: live.userId,
        exerciseId: live.exerciseId,
        oneRepMaxEst: live.oneRepMaxEst,
        maxWeightLb: live.maxWeightLb,
        updatedAt: live.updatedAt,
      }
    : null;

  // Flags a Smart Bar move: its weights below are per arm, and the apps show twice them as the bar total.
  const exercise = await prisma.exercise.findUnique({
    where: { id: params.exerciseId },
    select: { accessory: true, sides: true, unilateral: true, place: true },
  });

  const setLogs = await prisma.setLog.findMany({
    where: {
      ...LIVE_SET,
      exerciseId: params.exerciseId,
      // The set's own lifter; a set with none belongs to its session's owner.
      OR: [{ userId: params.userId }, { userId: null, session: { userId: params.userId } }],
    },
    orderBy: { timestamp: 'desc' },
    take: params.limit ?? 10,
  });

  return {
    unit: effectiveUnit,
    ...(exercise && isBarMove(exercise) ? { barMove: true } : {}),
    personalRecord: pr
      ? {
          ...pr,
          displayMaxWeight: formatWeight(pr.maxWeightLb, effectiveUnit),
          displayOneRepMaxEst: formatWeight(pr.oneRepMaxEst, effectiveUnit),
        }
      : null,
    recentLogs: setLogs.map((log) => ({
      ...log,
      displayWeight: formatWeight(log.weightLb, effectiveUnit),
      displayVolume: formatWeight(log.volumeLb, effectiveUnit, true),
    })),
  };
}

function normalizeScheduleDays(days?: number[]): string | undefined {
  if (days === undefined) return undefined;
  const clean = Array.from(
    new Set(days.filter((d) => Number.isInteger(d) && d >= 0 && d <= 6))
  ).sort((a, b) => a - b);
  return JSON.stringify(clean);
}

export async function createCustomWorkoutTemplate(params: {
  userId: string;
  name: string;
  description?: string;
  unit?: WeightUnit;
  blocks: WorkoutBlockInput[];
  scheduleDays?: number[];
}) {
  const user = await prisma.user.findFirst({ where: { id: params.userId, deletedAt: null } });
  if (!user) throw new Error(`User not found: ${params.userId}`);
  await assertExercisesExist(params.blocks);
  const effectiveUnit: WeightUnit =
    params.unit ?? (user.weightUnit === 'KG' ? 'KG' : 'LB');

  const canonicalBlocks = normalizeBlocksToCanonicalLb(params.blocks, effectiveUnit);
  const scheduleDaysJson = normalizeScheduleDays(params.scheduleDays);
  return prisma.workoutTemplate.create({
    data: {
      userId: params.userId,
      name: params.name,
      description: params.description,
      blocksJson: JSON.stringify(canonicalBlocks),
      ...(scheduleDaysJson !== undefined ? { scheduleDays: scheduleDaysJson } : {}),
    },
  });
}

export class ProgramTargetsEditError extends Error {}

// Older editors may round-trip blocks to rename a routine. Permit that only if the
// normalized execution fields and the ordered prescription are exactly preserved.
function sameProgramPrescription(previous: string, next: string): boolean {
  const signature = (json: string) => (JSON.parse(json) as WorkoutBlockInput[]).map(block => [
    block.blockType, block.restSeconds, block.setupSeconds ?? null,
    block.items.map(item => [
      item.exerciseId, item.sets, item.targetReps, item.targetSeconds ?? null, item.mode, item.modifierPct,
      item.targetWeightLb, item.accessory ?? null, item.autoWeight === true, item.programLoadPct ?? null,
      item.sourceSet ?? null, item.note ?? null, item.perSide ?? null,
      item.setTargets?.map(target => [target.reps ?? null, target.seconds ?? null, target.mode ?? null,
        target.modifierPct ?? null, target.programLoadPct ?? null, target.restSeconds ?? null,
        target.sourceSet ?? null, target.note ?? null]) ?? null,
    ]),
  ]);
  try { return JSON.stringify(signature(previous)) === JSON.stringify(signature(next)); }
  catch { return false; }
}

export async function updateCustomWorkoutTemplate(params: {
  templateId: string;
  name?: string;
  description?: string;
  unit?: WeightUnit;
  blocks?: WorkoutBlockInput[];
  scheduleDays?: number[];
  programTargets?: boolean;
}) {
  return prisma.$transaction(async tx => {
    const existing = await tx.workoutTemplate.findFirst({
      where: { id: params.templateId, deletedAt: null },
      include: { user: true },
    });
    if (!existing) throw new Error(`Workout template not found: ${params.templateId}`);
    if (params.blocks) {
      await assertExercisesExist(params.blocks, undefined, tx);
    }

    const effectiveUnit: WeightUnit =
      params.unit ?? (existing.user.weightUnit === 'KG' ? 'KG' : 'LB');

    const blocksJson = params.blocks
      ? JSON.stringify(normalizeBlocksToCanonicalLb(params.blocks, effectiveUnit))
      : undefined;
    if (blocksJson && !params.programTargets && requiresProgramTargetsJson(existing.blocksJson) &&
        !sameProgramPrescription(existing.blocksJson, blocksJson)) {
      throw new ProgramTargetsEditError(PROGRAM_TARGETS_TRAINER_NOTICE);
    }
    const scheduleDaysJson = normalizeScheduleDays(params.scheduleDays);

    return tx.workoutTemplate.update({
      where: { id: params.templateId },
      data: {
        ...(params.name !== undefined ? { name: params.name } : {}),
        ...(params.description !== undefined ? { description: params.description } : {}),
        ...(blocksJson !== undefined ? { blocksJson } : {}),
        ...(scheduleDaysJson !== undefined ? { scheduleDays: scheduleDaysJson } : {}),
      },
    });
  });
}

let queueMutationChain: Promise<void> = Promise.resolve();

// queuedAt is the queued workout's identity: a clear that names it (the kiosk's, after it starts
// that workout) must not remove one queued after it. Two queued in the same millisecond would
// share a plain timestamp, so each one issued is at least a millisecond after the last.
// The counter starts over on a restart, but the pending workout survives it in the database;
// with the clock moved back the server could issue the pending one's queuedAt again, so each one
// issued is also after the pending one. A clear matches only the pending one, so that's enough.
let lastIssuedQueuedAtMs = 0;

function nextQueuedAt(pendingQueuedAt?: string): string {
  const pendingMs = pendingQueuedAt ? Date.parse(pendingQueuedAt) : NaN;
  const floor = Number.isFinite(pendingMs) ? Math.max(pendingMs, lastIssuedQueuedAtMs) : lastIssuedQueuedAtMs;
  const now = Date.now();
  lastIssuedQueuedAtMs = now > floor ? now : floor + 1;
  return new Date(lastIssuedQueuedAtMs).toISOString();
}

function withQueuedWorkoutLock<T>(fn: () => Promise<T>): Promise<T> {
  const run = queueMutationChain.then(fn, fn);
  queueMutationChain = run.then(
    () => undefined,
    () => undefined
  );
  return run;
}

// Sync and shared routines do not necessarily pass through the REST editor.
// Validate the load rule without normalizing or dropping stored prescription fields.
const queuedLoads = z.array(z.object({
  items: z.array(z.object({
    autoWeight: z.unknown().optional(),
    programLoadPct: percentage,
    setTargets: z.array(z.object({ programLoadPct: percentage })).nullish(),
  }).refine(item => item.autoWeight === true ||
    (item.programLoadPct == null && !item.setTargets?.some(t => t.programLoadPct != null)),
    'Program load percentages require AUTO weight.')),
}));

export async function queueWorkoutForSession(params: {
  userId: string;
  templateId: string;
}): Promise<QueuedWorkoutPayload> {
  return withQueuedWorkoutLock(async () => {
    const user = await prisma.user.findFirst({
      where: { id: params.userId, deletedAt: null },
      select: { id: true },
    });
    if (!user) {
      throw new Error(`User not found: ${params.userId}`);
    }
    const template = await prisma.workoutTemplate.findFirst({
      where: { id: params.templateId, deletedAt: null },
    });
    if (!template) {
      throw new Error(`Workout template not found: ${params.templateId}`);
    }

    const blocks = JSON.parse(template.blocksJson);
    queuedLoads.parse(blocks);
    // The template may predate validation, or one of its exercises was deleted since it was saved.
    // Refuse before it reaches the Tonal rather than leave a step with no exercise mid-workout.
    await assertExercisesExist(
      blocks,
      "Can't queue this routine: edit it first, these exercises are missing or deleted"
    );
    // Read under the queue lock, from where a clear compares: the stored row and the in-memory one.
    const pendingRow = await prisma.appSetting.findUnique({
      where: { key: 'pending_queued_workout' },
    });
    let storedQueuedAt: string | undefined;
    try {
      storedQueuedAt = pendingRow
        ? (JSON.parse(pendingRow.value) as { queuedAt?: string }).queuedAt
        : undefined;
    } catch {
      storedQueuedAt = undefined;
    }
    const inMemoryQueuedAt = sessionCoordinator.getState().queuedWorkout?.queuedAt;
    const latestPendingQueuedAt = [storedQueuedAt, inMemoryQueuedAt]
      .filter((v): v is string => typeof v === 'string' && Number.isFinite(Date.parse(v)))
      .sort((x, y) => Date.parse(y) - Date.parse(x))[0];
    const payload: QueuedWorkoutPayload = {
      userId: params.userId,
      templateId: template.id,
      templateName: template.name,
      description: template.description,
      blocks,
      queuedAt: nextQueuedAt(latestPendingQueuedAt),
    };
    await prisma.appSetting.upsert({
      where: { key: 'pending_queued_workout' },
      create: { key: 'pending_queued_workout', value: JSON.stringify(payload) },
      update: { value: JSON.stringify(payload) },
    });
    sessionCoordinator.queueWorkout(payload);
    return payload;
  });
}

export async function getPendingQueuedWorkout(): Promise<QueuedWorkoutPayload | null> {
  const inMem = sessionCoordinator.getState().queuedWorkout;
  if (inMem) return queuedLoads.safeParse(inMem.blocks).success ? inMem : null;
  const row = await prisma.appSetting.findUnique({
    where: { key: 'pending_queued_workout' },
  });
  if (!row) return null;
  try {
    const queued = JSON.parse(row.value) as QueuedWorkoutPayload;
    return queuedLoads.safeParse(queued.blocks).success ? queued : null;
  } catch {
    return null;
  }
}

export async function clearPendingQueuedWorkout(expectedQueuedAt?: string): Promise<void> {
  return withQueuedWorkoutLock(async () => {
    await prisma.$transaction(async (tx) => {
      if (expectedQueuedAt) {
        const row = await tx.appSetting.findUnique({
          where: { key: 'pending_queued_workout' },
        });
        if (row) {
          let storedQueuedAt: string | undefined;
          try {
            storedQueuedAt = (JSON.parse(row.value) as { queuedAt?: string }).queuedAt;
          } catch {
            storedQueuedAt = undefined;
          }
          if (storedQueuedAt && storedQueuedAt !== expectedQueuedAt) {
            return;
          }
          await tx.appSetting.deleteMany({
            where: { key: 'pending_queued_workout', value: row.value },
          });
        }
        if (sessionCoordinator.getState().queuedWorkout?.queuedAt === expectedQueuedAt) {
          sessionCoordinator.clearQueuedWorkout();
        }
        return;
      }
      await tx.appSetting.deleteMany({
        where: { key: 'pending_queued_workout' },
      });
      sessionCoordinator.clearQueuedWorkout();
    });
  });
}

function resolveRunningServerUrl(): string | null {
  const explicit = process.env.SWONAL_SERVER_URL?.trim();
  if (explicit) {
    try {
      const parsed = new URL(explicit);
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
      return explicit.replace(/\/+$/, '');
    } catch {
      return null;
    }
  }
  const rawPort = process.env.PORT?.trim();
  const parsedPort = rawPort ? Number(rawPort) : 3000;
  const port = Number.isInteger(parsedPort) && parsedPort >= 1 && parsedPort <= 65535 ? parsedPort : 3000;
  return `http://127.0.0.1:${port}`;
}

/**
 * Best-effort notification to a co-located HTTP server after a catalog or program write when no
 * in-process callback was supplied (e.g. the standalone stdio MCP entrypoint).
 */
async function notifyRunningServer(resource: 'exercises' | 'programs'): Promise<void> {
  const baseUrl = resolveRunningServerUrl();
  if (!baseUrl) return;

  // Re-read settings so an apiToken generated by the HTTP server after stdio started is seen.
  invalidateRuntimeSettingsCache();
  const apiToken = configuredApiToken();
  const headers: Record<string, string> = apiToken ? { Authorization: `Bearer ${apiToken}` } : {};

  try {
    const res = await fetch(`${baseUrl}/api/${resource}/notify-updated`, {
      method: 'POST',
      headers,
      signal: AbortSignal.timeout(1500),
    });
    await res.body?.cancel().catch(() => {});
  } catch {
    // Standalone stdio runs without a live HTTP server must still succeed.
  }
}

export const notifyRunningServerExercisesUpdated = () => notifyRunningServer('exercises');

export interface SwonalMcpServerOptions {
  onProgramsChanged?: () => void | Promise<void>;
  /** Called after a tool adds or changes an exercise (the HTTP server tells web clients and the Tonal to refresh). */
  onExercisesChanged?: () => void | Promise<void>;
  /** The household theme library the REST routes use (one instance, so writes queue together and broadcast). */
  themeLibrary?: ThemeLibrary;
}

export function createSwonalMcpServer(options: SwonalMcpServerOptions = {}): McpServer {
  const notifyProgramsChanged = options.onProgramsChanged ?? (() => notifyRunningServer('programs'));
  const notifyExercisesChanged = options.onExercisesChanged ?? notifyRunningServerExercisesUpdated;
  const server = new McpServer({
    name: 'swonal-ui-mcp',
    version: '1.0.0',
  });

  // Resource 1: Full Exercise Catalog
  server.registerResource(
    'exercises-catalog',
    'swonal://exercises/catalog',
    {
      title: 'Tonal Exercise Catalog',
      description:
        'Complete list of Tonal movements, muscle groups, accessories, and arm positions: recommended* plus allowed* sets ' +
        '(empty = recommended only). Height 1 bottom-9 top; rotation 1 stowed, 2-6 latches; angle 1 down-5 up. ' +
        'sides: together, alternating or one-side; list_exercises says how targetReps counts for each.',
      mimeType: 'application/json',
    },
    async (uri) => {
      const exercises = await getExercisesCatalog();
      return {
        contents: [
          {
            uri: uri.href,
            mimeType: 'application/json',
            text: JSON.stringify(exercises, null, 2),
          },
        ],
      };
    }
  );

  // Resource 2: User Profile & Personal Records
  server.registerResource(
    'user-profile-and-prs',
    new ResourceTemplate('swonal://users/{userId}/profile-and-prs', {
      list: async () => {
        const users = await prisma.user.findMany({ select: { id: true, name: true } });
        return {
          resources: users.map((u) => ({
            uri: `swonal://users/${u.id}/profile-and-prs`,
            name: `${u.name} Profile & PRs`,
            mimeType: 'application/json',
          })),
        };
      },
    }),
    {
      title: 'User Profile & Personal Records',
      description:
        'User profile preferences, 1RM estimates, max weights, and recent volume trends. ' +
        'For recent workouts with new records, next-weight hints and effort, call get_workout_history. ' +
        PER_ARM_READ_NOTE,
      mimeType: 'application/json',
    },
    async (uri, variables) => {
      const userId = String(variables.userId);
      const data = await getUserProfileAndPrs(userId);
      return {
        contents: [
          {
            uri: uri.href,
            mimeType: 'application/json',
            text: JSON.stringify(data, null, 2),
          },
        ],
      };
    }
  );

  // Resource 3: User Workouts (Templates & Sessions)
  server.registerResource(
    'user-workouts',
    new ResourceTemplate('swonal://users/{userId}/workouts', {
      list: async () => {
        const users = await prisma.user.findMany({ select: { id: true, name: true } });
        return {
          resources: users.map((u) => ({
            uri: `swonal://users/${u.id}/workouts`,
            name: `${u.name} Workout Templates & Sessions`,
            mimeType: 'application/json',
          })),
        };
      },
    }),
    {
      title: 'User Workout Templates & Session Logs',
      description:
        'Custom workout templates and recent completed workout sessions. ' +
        RETURNED_WEIGHTS_NOTE +
        ' Session totalVolume and set logs\' weightLb, targetWeightLb and volumeLb are pounds too.',
      mimeType: 'application/json',
    },
    async (uri, variables) => {
      const userId = String(variables.userId);
      const data = await getUserWorkouts(userId);
      return {
        contents: [
          {
            uri: uri.href,
            mimeType: 'application/json',
            text: JSON.stringify(data, null, 2),
          },
        ],
      };
    }
  );

  // Resource 4: what each resistance mode does, and how to program modifierPct
  server.registerResource(
    'resistance-modes',
    'swonal://modes',
    {
      title: 'Resistance Modes Guide',
      description:
        'What each workout item mode (standard, eccentric, chains, spotter, burnout, smart_flex) really does on the Tonal, how to combine one with spotter or burnout, ' +
        'what modifierPct means for it, when to use it, safety notes, and rules for programming them. Read before using any mode but standard.',
      mimeType: 'application/json',
    },
    async (uri) => ({
      contents: [
        {
          uri: uri.href,
          mimeType: 'application/json',
          text: JSON.stringify(resistanceModesDocument(), null, 2),
        },
      ],
    })
  );

  // Tool 1: list_exercises
  registerZodTool(
    server,
    'list_exercises',
    {
      title: 'List Exercises',
      description: LIST_EXERCISES_DESCRIPTION,
      schema: z.object({
        muscleGroup: z.string().optional(),
        accessory: AccessorySchema.optional(),
        unilateral: z.boolean().optional(),
        sides: z.enum(SIDES).optional().describe(SIDES_FILTER_DESCRIPTION),
        place: z.enum(PLACES).optional().describe('Only exercises done on the Tonal (tonal) or away from it (off-tonal).'),
        tracking: z.enum(TRACKING).optional().describe('Only exercises measured in reps or time.'),
      }),
    },
    async ({ muscleGroup, accessory, unilateral, sides, place, tracking }) => {
      const exercises = await getExercisesCatalog({ muscleGroup, accessory, unilateral, sides, place, tracking });
      return {
        content: [{ type: 'text', text: JSON.stringify(exercises, null, 2) }],
      };
    }
  );

  // Tools 1b-1c: create_exercise / update_exercise (services/exerciseWrites.ts, shared with REST)
  registerZodTool(
    server,
    'create_exercise',
    { title: 'Create Exercise', description: CREATE_EXERCISE_DESCRIPTION, schema: CreateExerciseToolSchema },
    async (args) => {
      const input = parseToolArgs(CreateExerciseSchema, {
        ...args,
        accessory: args.accessory ?? defaultAccessoryFor(args.place),
      });
      const created = await createExercise(input, { onNameTaken: 'refuse' });
      await notifyExercisesChanged();
      return {
        content: [
          { type: 'text', text: JSON.stringify({ status: 'created', exercise: toApiExerciseRow(created) }, null, 2) },
        ],
      };
    }
  );

  registerZodTool(
    server,
    'update_exercise',
    { title: 'Update Exercise', description: UPDATE_EXERCISE_DESCRIPTION, schema: UpdateExerciseToolSchema },
    async ({ exerciseId, ...fields }) => {
      const updated = await updateExercise(exerciseId, parseToolArgs(UpdateExerciseSchema, fields));
      await notifyExercisesChanged();
      return {
        content: [
          { type: 'text', text: JSON.stringify({ status: 'updated', exercise: toApiExerciseRow(updated) }, null, 2) },
        ],
      };
    }
  );

  // Tool 2: get_user_strength_history
  registerZodTool(
    server,
    'get_user_strength_history',
    {
      title: 'Get User Strength History',
      description:
        'Retrieve past performance logs and 1RM metrics for a specific user and exercise. ' +
        'unit (the call\'s, else the lifter\'s own setting) is the unit of the display* fields only: ' +
        'the raw weights (recentLogs weightLb, targetWeightLb and volumeLb; personalRecord maxWeightLb and oneRepMaxEst) are always pounds, ' +
        'so send unit "LB" with those to the workout tools. ' +
        PER_ARM_READ_NOTE,
      schema: z.object({
        userId: z.string().uuid(),
        exerciseId: z.string().uuid(),
        limit: z.number().int().min(1).max(50).default(10),
        unit: z.enum(['LB', 'KG']).optional(),
      }),
    },
    async ({ userId, exerciseId, limit, unit }) => {
      const result = await getUserStrengthHistory({ userId, exerciseId, limit, unit });
      return {
        content: [{ type: 'text', text: JSON.stringify(result, null, 2) }],
      };
    }
  );

  // Tool 2b: get_workout_history (services/workoutHistory.ts)
  registerZodTool(
    server,
    'get_workout_history',
    { title: 'Get Workout History', description: WORKOUT_HISTORY_TOOL_DESCRIPTION, schema: WorkoutHistoryArgsSchema },
    async (args) => ({
      content: [{ type: 'text', text: JSON.stringify(await getWorkoutHistory(args)) }],
    })
  );

  registerZodTool(server, 'browse_program_library', {
    title: 'Browse Program Library',
    description: 'Search V1 programs, use id for days or workoutId for sets. maxMinutes limits the longest workout. Pass the program id to enroll_library_program.',
    schema: z.object({
      id: z.string().min(1).max(128).optional(), workoutId: z.string().min(1).max(128).optional(),
      search: z.string().optional(), offset: z.number().int().min(0).default(0),
      level: programInput.shape.level, weeks: z.number().int().positive().optional(),
      daysPerWeek: z.number().int().min(1).max(7).optional(), maxMinutes: z.number().positive().optional(),
      goal: z.string().optional(), trainingType: z.string().optional(), bodyArea: z.string().optional(),
      excludeEquipment: z.enum(['StraightBar','Rope','Bench','Roller','AnkleStraps']).optional(),
    }),
  }, async ({ id, workoutId, search, offset, level, weeks, daysPerWeek, maxMinutes, goal, trainingType, bodyArea, excludeEquipment }) => {
    const rows = await readProgramLibrary(id, workoutId);
    const matches = id || workoutId ? rows : rows.filter(p =>
      (!search || String(p.name).toLowerCase().includes(search.toLowerCase())) &&
      (!level || p.level === level) && (!weeks || p.weeks === weeks) &&
      (!daysPerWeek || p.workoutsPerWeek === daysPerWeek) &&
      (!maxMinutes || (p.maxSeconds != null && Number(p.maxSeconds) <= maxMinutes * 60)) &&
      (!goal || String(p.goals).split(',').includes(goal)) && (!trainingType || p.trainingType === trainingType) &&
      (!bodyArea || String(p.regions).split(',').includes(bodyArea.toUpperCase())) &&
      (!excludeEquipment || !String(p.equipment).split(',').includes(excludeEquipment)));
    return { content: [{ type: 'text', text: JSON.stringify({ total: matches.length, results: matches.slice(offset, offset + 25) }) }] };
  });

  registerZodTool(server, 'enroll_library_program', {
    title: 'Prepare a library program',
    description: 'Prepare the imported program for a lifter, or resume an existing enrollment. Returns progress and saved template IDs. Queue the next template separately to start.',
    schema: libraryInput,
  }, async args => {
    const program = await enrollLibraryProgram(args);
    await notifyProgramsChanged();
    return { content: [{ type: 'text', text: JSON.stringify(program) }] };
  });

  registerZodTool(server, 'create_library_program', {
    title: 'Create a shared V1 library program',
    description: 'Publish a reusable program for all profiles without enrolling anyone or starting a workout. Define workouts with list_exercises IDs or V1 catalog keys. Each step takes reps or seconds, per side for one-side movements. Weeks can also reference workoutId values from browse_program_library. Never include personal loads or private notes. Returns libraryId.',
    schema: libraryProgramInput,
  }, async args => {
    const result = await createLibraryProgram(args);
    if (result.created) await notifyProgramsChanged();
    if (result.movementsAdded) await notifyExercisesChanged();
    return { content: [{ type: 'text', text: JSON.stringify(result) }] };
  });

  registerZodTool(server, 'create_training_program', {
    title: 'Create Training Program',
    description: 'Save a multi-week program for one lifter. Use list_workout_templates or create_custom_workout for IDs. Saving does not queue or start a workout.',
    schema: programInput,
  }, async args => {
    const program = await createProgram(args);
    await notifyProgramsChanged();
    return { content: [{ type: 'text', text: JSON.stringify(program) }] };
  });

  registerZodTool(server, 'manage_training_program', {
    title: 'Manage a training program run',
    description: 'Pause, resume, leave, repeat, skip next, move, schedule weekdays, add an extra routine, replace an exercise, toggle favorite or reminder. Use zero-based index and current revision from list_training_programs. Repeat preserves history. Never starts resistance.',
    schema: changeSchema,
  }, async args => {
    const program = await changeProgram(args);
    await notifyProgramsChanged();
    return { content: [{ type: 'text', text: JSON.stringify(program) }] };
  });

  registerZodTool(server, 'list_training_programs', {
    title: 'List Training Programs',
    description: 'List plans and completed day counts. The next template is weeks.flat()[completed].',
    schema: programInput.pick({ userId: true }),
  }, async ({ userId }) => ({ content: [{ type: 'text', text: JSON.stringify(await listPrograms(userId)) }] }));

  // Tool 3: create_custom_workout
  registerZodTool(
    server,
    'create_custom_workout',
    {
      title: 'Create Custom Workout',
      description:
        'Design and store a new structured workout template for a user. Weights are in unit (left out: the lifter\'s own unit setting) and stored as pounds (5-200 lb). The weight is per cable: when the set loads, the Tonal lowers anything above 100 lb per cable on a Tonal 1 (125 on a Tonal 2). ' +
        WORKOUT_ITEM_TOOL_NOTE +
        ' If you build a fresh one-off workout each time, archive old ones with archive_workout so the lifter\'s routine list stays short (archived ones keep their history and can be restored). ' +
        SIDES_TOOL_NOTE,
      schema: z.object({
        userId: z.string().uuid(),
        name: z.string().min(1),
        description: z.string().optional(),
        unit: z.enum(['LB', 'KG']).optional().describe(WEIGHT_UNIT_DESCRIPTION),
        blocks: z.array(WorkoutBlockSchema).min(1),
      }),
    },
    async ({ userId, name, description, unit, blocks }) => {
      const template = await createCustomWorkoutTemplate({
        userId,
        name,
        description,
        unit,
        blocks,
      });
      return {
        content: [
          {
            type: 'text',
            text: JSON.stringify(
              { status: 'created', templateId: template.id, name: template.name },
              null,
              2
            ),
          },
        ],
      };
    }
  );

  // Tool 4: update_workout_template
  registerZodTool(
    server,
    'update_workout_template',
    {
      title: 'Update Workout Template',
      description:
        'Update blocks, name, or description of an existing workout template. Blocks replace the whole routine. ' +
        'Set programTargets to true only when intentionally replacing native per-set prescriptions with a complete set of blocks. Blocks read back from list_workout_templates, queue_workout_for_session or swonal://users/{userId}/workouts are in pounds: send unit "LB" with them. ' +
        WORKOUT_ITEM_TOOL_NOTE +
        ' ' +
        SIDES_TOOL_NOTE,
      schema: z.object({
        templateId: z.string().uuid(),
        programTargets: z.boolean().optional().describe('Explicitly replace native program prescriptions.'),
        name: z.string().min(1).optional(),
        description: z.string().optional(),
        unit: z.enum(['LB', 'KG']).optional().describe(WEIGHT_UNIT_DESCRIPTION),
        blocks: z.array(WorkoutBlockSchema).min(1).optional(),
      }),
    },
    async ({ templateId, name, description, unit, blocks, programTargets }) => {
      const updated = await updateCustomWorkoutTemplate({
        templateId,
        programTargets,
        name,
        description,
        unit,
        blocks,
      });
      return {
        content: [
          {
            type: 'text',
            text: JSON.stringify(
              { status: 'updated', templateId: updated.id, name: updated.name },
              null,
              2
            ),
          },
        ],
      };
    }
  );

  // Tool 5: queue_workout_for_session
  registerZodTool(
    server,
    'queue_workout_for_session',
    {
      title: 'Queue Workout For Session',
      description:
        'Pre-load a workout template onto the Tonal portrait screen so the lifter can walk up and start. ' +
        'Returns the queued routine, blocks included. ' +
        RETURNED_WEIGHTS_NOTE,
      schema: z.object({
        userId: z.string().uuid(),
        templateId: z.string().uuid(),
      }),
    },
    async ({ userId, templateId }) => {
      const queued = await queueWorkoutForSession({ userId, templateId });
      // Queueing leaves an archived routine archived; say so, so the agent can unarchive it if wanted.
      const archived = await prisma.workoutTemplate.count({ where: { id: templateId, archivedAt: { not: null } } });
      return {
        content: [
          {
            type: 'text',
            text: JSON.stringify(
              { status: 'queued', ...queued, unit: STORED_WEIGHT_UNIT, ...(archived > 0 ? { templateArchived: true } : {}) },
              null,
              2
            ),
          },
        ],
      };
    }
  );

  // Tool 6: list_workout_templates
  registerZodTool(
    server,
    'list_workout_templates',
    {
      title: 'List Workout Templates',
      description:
        'List saved routines (workout templates), without archived ones unless asked. archived: exclude (default), only, include. ' +
        'sort: newest (created, default), recent (last completed first, never-done after), name (A-Z). ' +
        'Each entry has archivedAt and lastCompletedAt; set includeBlocks for the full blocks (with unit). ' +
        RETURNED_WEIGHTS_NOTE,
      schema: z.object({
        userId: z.string().uuid().optional(),
        archived: z.enum(ARCHIVED_FILTERS).default('exclude'),
        sort: z.enum(ROUTINE_SORTS).default('newest'),
        includeBlocks: z.boolean().default(false),
      }),
    },
    async ({ userId, archived, sort, includeBlocks }) => {
      const templates = await listWorkoutTemplates({ userId, archived, sort });
      const rows = templates.map((t) => {
        let blocks: unknown[] = [];
        try {
          const parsed = JSON.parse(t.blocksJson);
          if (Array.isArray(parsed)) blocks = parsed;
        } catch {
          // Unreadable blocks: listed with no blocks.
        }
        return {
          templateId: t.id,
          userId: t.userId,
          name: t.name,
          description: t.description,
          createdAt: t.createdAt.toISOString(),
          archivedAt: t.archivedAt ? t.archivedAt.toISOString() : null,
          lastCompletedAt: t.lastCompletedAt ? t.lastCompletedAt.toISOString() : null,
          blockCount: blocks.length,
          setCount: countPlannedSets(blocks),
          ...(includeBlocks ? { unit: STORED_WEIGHT_UNIT, blocks } : {}),
        };
      });
      return {
        content: [{ type: 'text', text: JSON.stringify({ count: rows.length, templates: rows }, null, 2) }],
      };
    }
  );

  // Tools 7-8: archive_workout / unarchive_workout
  for (const [name, archived] of [
    ['archive_workout', true],
    ['unarchive_workout', false],
  ] as const) {
    registerZodTool(
      server,
      name,
      {
        title: archived ? 'Archive Workout' : 'Unarchive Workout',
        description: archived
          ? 'Archive a saved routine: it leaves the main routine list and the "today" pick, but is not deleted. ' +
            'Its workout history stays, it can still be started or queued, and unarchive_workout restores it. ' +
            'Use it to tidy up one-off workouts the lifter has done.'
          : 'Restore an archived routine to the main routine list (and its schedule days, if it had any).',
        schema: z.object({ templateId: z.string().uuid() }),
      },
      async ({ templateId }) => {
        const updated = await setTemplateArchived(templateId, archived);
        if (!updated) throw new Error(`Workout template not found: ${templateId}`);
        return {
          content: [
            {
              type: 'text',
              text: JSON.stringify(
                {
                  status: archived ? 'archived' : 'unarchived',
                  templateId: updated.id,
                  name: updated.name,
                  archivedAt: updated.archivedAt ? updated.archivedAt.toISOString() : null,
                },
                null,
                2
              ),
            },
          ],
        };
      }
    );
  }

  // Theme tools (mcp/themeTools.ts): the household theme library, as the Companion's Themes page uses it.
  // Without the server's instance (the stdio server) they get their own, and kiosks see changes at their next poll.
  registerZodTool(server, 'get_coach_script_guide', {
    title: 'Get Coach Script Guide',
    description: 'How to write what the kiosk\'s spoken coach says during a routine (setupSeconds, coach and coachDays in its blocks): the moments, lengths, style, checks and a full example. Read it before writing or changing a script.',
    schema: z.object({}),
  }, async () => ({ content: [{ type: 'text', text: COACH_SCRIPT_GUIDE }] }));

  registerThemeTools(
    server,
    registerZodTool,
    options.themeLibrary ?? new ThemeLibrary(prisma),
    options.themeLibrary !== undefined
  );

  return server;
}
