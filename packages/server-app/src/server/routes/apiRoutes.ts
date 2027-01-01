import { snapshotProgramLibrary } from '../services/backupService';
import { requiresProgramTargetsJson, PROGRAM_TARGETS_TRAINER_NOTICE } from '../../routineCompatibility';
import express, { Response, Router } from 'express';
import rateLimit from 'express-rate-limit';
import { applySyncBundle, buildRestoreBundle, SYNC_PROTOCOL_VERSION } from './syncRoutes';
import { extractRestoreBundleFromSqlite } from '../services/sqliteBackupImport';
import { programWeight } from '../../programModes';
import { importCatalog, programWorkouts } from '../services/programImport';
import { enrollLibraryProgram, standaloneWorkout } from '../services/libraryEnrollment';
import { editSchema, programShelf } from '../services/programShelf';
import { readProgramLibrary } from '../services/programLibrary';
import { changeProgram, createProgram, deleteProgram, InvalidProgram, listPrograms, programInput, programClock } from '../services/programs';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { z } from 'zod';
import { SetPlanSchema, keepsWorkInTurn, loggedSetCount, setPlanColumns } from '../setPlan';
import { MAX_SET_REPS, assistedColumns, clampAssistedReps, countedAssistedVolumeLb, setVolumeLb } from '../setVolume';
import { prisma } from '../db';
import { isRequestAuthenticated } from '../services/authService';
import { buildHealthSummary } from '../services/healthService';
import { getServerMode } from '../config';
import {
  createCustomWorkoutTemplate,
  ProgramTargetsEditError,
  getExercisesCatalog,
  queueWorkoutForSession,
  updateCustomWorkoutTemplate,
  WorkoutBlockSchema,
} from '../mcp/mcpServer';
import { RESISTANCE_MODES } from '../mcp/resistanceModes';
import { COMPOSITE_MODES } from '../modeCombos';
import { endDeletedActiveSession, PausedWorkoutSummary, sessionCoordinator } from '../services/sessionState';
import {
  lastCompletedByTemplate,
  listWorkoutTemplates,
  parseArchivedFilter,
  parseRoutineSort,
  setTemplateArchived,
} from '../services/routineList';
import { aiCoachService } from '../services/aiCoach';
import { loadMuscleReadiness } from '../services/muscleReadiness';
import { computeOverloadSuggestion, OVERLOAD_RECENT_SET_COUNT } from '../services/overloadSuggestion';
import {
  DEFAULT_MAX_HR_BPM,
  heartRateZonesFromMaxHr,
  LiveHeartRateStore,
  parseHeartRateSummaryJson,
} from '../services/heartRate';
import {
  getDemoPipEnabled,
  getEffectivePublicBaseUrl,
  getExperimentalModesEnabled,
  getPublicUrlOverride,
  setDemoPipEnabled,
  setExperimentalModesEnabled,
  setPublicUrlOverride,
} from '../services/runtimeSettings';
import { homeAssistantBus } from '../integrations/homeAssistantBus';
import { nextScreenPrefsRevision, readStoredScreenPrefs, ScreenPrefsSchema } from '../utils/screenPrefs';
import { publishWorkout } from '../services/nostrFriendsService';
import { LIVE_SESSION, LIVE_SET, liveRecords, recomputeSessionVolume, workingMaxWeightLb } from '../services/historyEdits';
import { rotationWeightHold } from '../services/rotationWeight';
import {
  cappedModifierPct,
  effectiveModifierPct,
  estimateOneRepMaxLb,
  formatWeight,
  isExperimentalSetMode,
  MAX_WEIGHT_LB,
  MIN_WEIGHT_LB,
  safeBaseWeightLb,
  WeightUnit,
} from '../utils/units';
import { toApiExerciseRow } from '../utils/exerciseFields';
import {
  createExercise,
  CreateExerciseSchema,
  ExerciseWriteError,
  SafeMediaUrlSchema,
  updateExercise,
  UpdateExerciseSchema,
} from '../services/exerciseWrites';

export interface DaemonCommandSender {
  sendToDaemon: (msg: Record<string, unknown>) => boolean;
  broadcastToClients: (msg: Record<string, unknown>) => void;
  notifyTonalSyncPoke?: (originDeviceId?: string) => void;
  isDaemonConnected: () => boolean;
  isTonalSyncConnected?: () => boolean;
  /**
   * Returns a refusal if connected hardware has weight engaged or stale/unconfirmed telemetry,
   * or null when hardware is disconnected or freshly confirmed disengaged.
   */
  getHardwareDisengageRefusal?: () => { code: string; reason: string } | null;
  /** Fail-safe WEIGHT OFF (daemon socket and loopback HTTP), sent before an active workout ends abnormally. */
  disableResistance: () => Promise<boolean>;
  updateExperimentalModes?: (enabled: boolean) => Promise<{ ok: boolean; enabled: boolean }>;
}

const UserBaseSchema = z.object({
  name: z.string().min(1).max(40),
  avatarColor: z.string().regex(/^#[0-9A-Fa-f]{6}$/),
  accentColor: z.string().regex(/^#[0-9A-Fa-f]{6}$/),
  themeMode: z.enum(['dark', 'light', 'system']),
  weightUnit: z.enum(['LB', 'KG']),
  preferredMusicProvider: z.string(),
  // java.util.Calendar day (1 = Sunday, 2 = Monday). On create, left out or null = no stored week
  // start (the region default), as on the kiosk. On update (below), left out or null = keep the
  // stored value: reads return null for a profile with no week start, and the kiosk route and
  // /sync/push treat null the same way.
  weekStart: z.number().int().min(1).max(7).nullish(),
});

const CreateUserSchema = UserBaseSchema.extend({
  avatarColor: UserBaseSchema.shape.avatarColor.default('#3B82F6'),
  accentColor: UserBaseSchema.shape.accentColor.default('#00F0FF'),
  themeMode: UserBaseSchema.shape.themeMode.default('dark'),
  weightUnit: UserBaseSchema.shape.weightUnit.default('LB'),
  preferredMusicProvider: UserBaseSchema.shape.preferredMusicProvider.default('spotify'),
});

const UpdateUserSchema = UserBaseSchema.partial();

const ScheduleDaysSchema = z.array(z.number().int().min(0).max(6)).max(7);

const CreateTemplateSchema = z.object({
  userId: z.string().uuid(),
  name: z.string().min(1),
  description: z.string().optional(),
  unit: z.enum(['LB', 'KG']).optional(),
  blocks: z.array(WorkoutBlockSchema).min(1),
  scheduleDays: ScheduleDaysSchema.optional(),
});

const UpdateTemplateSchema = z.object({
  name: z.string().min(1).optional(),
  description: z.string().optional(),
  unit: z.enum(['LB', 'KG']).optional(),
  blocks: z.array(WorkoutBlockSchema).min(1).optional(),
  scheduleDays: ScheduleDaysSchema.optional(),
});

function parseScheduleDays(raw: string | null | undefined): number[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((d): d is number => Number.isInteger(d) && d >= 0 && d <= 6);
  } catch {
    return [];
  }
}

const CreateSessionSchema = z.object({
  userId: z.string().uuid(),
  templateId: z.string().uuid().optional().nullable(),
});

/** The modes a logged set (and the step it is followed by) can name, the six combined ones included. */
const SET_MODES = [
  'standard',
  'eccentric',
  'chains',
  'spotter',
  'burnout',
  'smart_flex',
  'bell_eccentric',
  'reverse_chains_eccentric',
  'chains_eccentric',
  'quadratic_eccentric',
  'perturbation',
  'reverse_chains',
  'eccentric_reduction',
  ...COMPOSITE_MODES,
] as const;

/**
 * The routine step a logged set is followed by, sent by the web client so a Work-In rotation can give the partner a
 * load for the step they lift next. Program steps use the incoming lifter’s live records and rep goal.
 * Ordinary AUTO steps retain their existing kiosk-specific behavior.
 */
const NextStepSchema = z.object({
  exerciseId: z.string().uuid(),
  mode: z.enum(SET_MODES),
  modifierPct: z.number().int().min(0).max(100),
  targetWeightLb: z.number(),
  targetReps: z.number().int().min(1).optional().catch(undefined),
  autoWeight: z.boolean().optional().catch(undefined),
  // Descriptive fields such as sourceSet are stripped, never used to select the load.
  programLoadPct: z.number().min(1).max(100).nullish().transform(value => value ?? undefined),
});

const LogSetSchema = z.object({
  userId: z.string().uuid().optional(),
  exerciseId: z.string().uuid(),
  setNumber: z.number().int().min(1),
  mode: z.enum(SET_MODES).default('standard'),
  modifierPct: z.number().int().min(0).max(100).default(0),
  weightLb: z.number().min(MIN_WEIGHT_LB).max(MAX_WEIGHT_LB),
  repsCompleted: z.number().int().min(0).max(500),
  // Lighter reps an assist gave the set, apart from repsCompleted (full-weight reps), and their
  // volume; omitted or null = not measured. Clamped when saved (setVolume.ts).
  assistedReps: z.number().int().min(0).max(MAX_SET_REPS).optional().nullable(),
  assistedVolumeLb: z.number().min(0).optional().nullable(),
  rpe: z.number().min(1).max(10).optional().nullable(),
  restSeconds: z.number().int().min(0).max(3600000).default(60),
  // Keep the legacy fallback for clients without a program prescription. The route
  // rejects a supplied prescription that failed parsing before saving or rotating.
  nextStep: NextStepSchema.nullish().catch(undefined),
}).merge(SetPlanSchema);

/** The lighter reps' volume an export shows: the part the set's volume counts (capped by its weight). */
function exportedAssistedVolume<T>(
  log: { weightLb: number; repsCompleted: number; assistedReps: number | null; assistedVolumeLb: number | null },
  unit: WeightUnit,
  none: T
): number | T {
  const lb = countedAssistedVolumeLb(log.weightLb, log.repsCompleted, log.assistedReps, log.assistedVolumeLb);
  return lb == null ? none : formatWeight(lb, unit);
}

/**
 * What a Work-In rotation after [set] loads the partner for: the step they lift next when the client named one that
 * differs from the set (another exercise, or the same one in another mode or effective %) in a mode the daemon takes
 * (an experimental one only once the owner has opted in), else the set itself. `fallbackLb` is their weight when they
 * have no best on the exercise: the step's prescribed weight, or the set's.
 */
function partnerLoadStep(set: z.infer<typeof LogSetSchema>): {
  exerciseId: string;
  mode: (typeof SET_MODES)[number];
  modifierPct: number;
  fallbackLb: number;
  programLoadPct?: number;
  targetReps?: number;
} {
  const next = set.nextStep;
  if (next?.programLoadPct != null && isExperimentalSetMode(next.mode) && !getExperimentalModesEnabled()) {
    return { exerciseId: next.exerciseId, mode: 'standard', modifierPct: 0, fallbackLb: 5,
      programLoadPct: next.programLoadPct };
  }
  if (
    next &&
    (!isExperimentalSetMode(next.mode) || getExperimentalModesEnabled()) &&
    (next.programLoadPct != null || next.exerciseId !== set.exerciseId ||
      next.mode !== set.mode ||
      effectiveModifierPct(next.mode, next.modifierPct) !== effectiveModifierPct(set.mode, set.modifierPct))
  ) {
    return {
      exerciseId: next.exerciseId,
      mode: next.mode,
      modifierPct: next.modifierPct,
      fallbackLb: next.targetWeightLb,
      programLoadPct: next.programLoadPct,
      targetReps: next.targetReps,
    };
  }
  return loggedLoadStep(set);
}

/** The logged [set] itself, as [partnerLoadStep] gives it when no next step applies. */
function loggedLoadStep(set: z.infer<typeof LogSetSchema>): ReturnType<typeof partnerLoadStep> {
  return { exerciseId: set.exerciseId, mode: set.mode, modifierPct: set.modifierPct, fallbackLb: set.weightLb };
}

/**
 * The server's own rotation load for [step] at the partner's best [maxLb] on its exercise (null: none): 85% of it,
 * else the step's weight, as the base within 5 lb and the motor's per-cable top (safeBaseWeightLb,
 * motorMaxPerCableLb), sent with the mode's % trimmed so the peak stays within that top (cappedModifierPct: a load
 * whose peak goes over it is refused by the daemon, and the previous lifter's weight would stay on). The step's
 * stored % is not changed; only what is sent. Flagged, so the
 * daemon refuses it while the weight is engaged (or its board link is down) instead of changing the weight mid-lift.
 * [offTonal]: the exercise is done off the Tonal (dumbbells, bodyweight), so only the motor's lowest weight, in
 * standard, goes out: the weight logged for it is a dumbbell's, never one for the cables.
 */
function rotationLoad(step: ReturnType<typeof partnerLoadStep>, maxLb: number | null, offTonal = false, oneRepMax?: number) {
  if (offTonal) {
    return { type: 'set_weight', weight_lb: MIN_WEIGHT_LB, profile: 'standard', modifier_pct: 0, require_disengaged: true };
  }
  // A program with no rep goal or history must use the minimum, not an outgoing weight.
  const rawTarget = step.programLoadPct != null
    ? step.targetReps == null ? MIN_WEIGHT_LB : programWeight(step.programLoadPct, step.targetReps, maxLb, oneRepMax)
    : maxLb != null ? Math.round((maxLb * 0.85) / 5) * 5 : step.fallbackLb;
  const baseLb = safeBaseWeightLb(rawTarget);
  return {
    type: 'set_weight',
    weight_lb: baseLb,
    profile: step.mode,
    modifier_pct: cappedModifierPct(baseLb, step.mode, step.modifierPct),
    require_disengaged: true,
  };
}

/** Whether any string (key or value) anywhere in a parsed JSON value contains `needle`. */
function jsonMentions(value: unknown, needle: string): boolean {
  if (typeof value === 'string') return value.includes(needle);
  if (Array.isArray(value)) return value.some((v) => jsonMentions(v, needle));
  if (typeof value === 'object' && value !== null) {
    return Object.entries(value).some(([k, v]) => k.includes(needle) || jsonMentions(v, needle));
  }
  return false;
}

/**
 * Whether a blocks array (`[{ items: [{ exerciseId }] }]`) uses `exerciseId`, comparing
 * decoded ids (so a JSON escape like `\u0061` can't hide one). Anything that isn't that
 * shape (including an item without a string `exerciseId`) counts as a use if `mentionsIt`
 * says the routine mentions the id anywhere: if we can't rule the reference out we fail closed.
 */
function blocksReferenceExercise(blocks: unknown, exerciseId: string, mentionsIt: () => boolean): boolean {
  if (!Array.isArray(blocks)) return mentionsIt();
  for (const block of blocks) {
    const items = typeof block === 'object' && block !== null ? (block as { items?: unknown }).items : undefined;
    if (!Array.isArray(items)) return mentionsIt();
    for (const item of items) {
      if (typeof item !== 'object' || item === null || Array.isArray(item)) return mentionsIt();
      const id = (item as { exerciseId?: unknown }).exerciseId;
      if (typeof id !== 'string') return mentionsIt();
      if (id === exerciseId) return true;
    }
  }
  return false;
}

/**
 * Whether serialized JSON holding blocks uses `exerciseId`. `pickBlocks` selects
 * the blocks array from the parsed value (default: the value itself). JSON that
 * can't be parsed counts as a use if its raw text mentions the id (fail closed).
 */
function jsonReferencesExercise(
  raw: string,
  exerciseId: string,
  pickBlocks: (parsed: unknown) => unknown = (parsed) => parsed
): boolean {
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return raw.includes(exerciseId);
  }
  let blocks: unknown;
  try {
    blocks = pickBlocks(parsed);
  } catch {
    blocks = undefined;
  }
  return blocksReferenceExercise(blocks, exerciseId, () => jsonMentions(parsed, exerciseId));
}

export function createApiRouter(
  bridge: DaemonCommandSender,
  liveHeartRateStore?: LiveHeartRateStore
): Router {
  const router = Router();
  const liveHeartRate = liveHeartRateStore ?? new LiveHeartRateStore();

  // Public, for liveness checks and the kiosk's version check. Sync and backup details are added only
  // for callers the rest of /api would accept: they show when someone trains and what has failed.
  router.get('/health', async (req, res) => {
    const base = {
      status: 'ok',
      syncProtocolVersion: SYNC_PROTOCOL_VERSION,
      programTargetsSync: true,
      serverMode: getServerMode(),
      daemonConnected: bridge.isDaemonConnected(),
      timestamp: new Date().toISOString(),
    };
    if (!isRequestAuthenticated(req)) {
      res.json(base);
      return;
    }
    try {
      res.json({ ...base, ...(await buildHealthSummary()) });
    } catch (err) {
      console.warn('[Health] Could not build the health summary:', err);
      res.json(base);
    }
  });

const PUBLIC_USER_SELECT = {
  id: true,
  name: true,
  avatarColor: true,
  preferredMusicProvider: true,
  themeMode: true,
  accentColor: true,
  weightUnit: true,
  weekStart: true,
  nostrPubKeyHex: true,
  nostrNpub: true,
  nostrRelays: true,
  shareWorkouts: true,
  createdAt: true,
  updatedAt: true,
} as const;

  const countTemplateSteps = async (blocksJson?: string | null): Promise<number | null> => {
    if (!blocksJson) return null;
    try {
      const blocks = JSON.parse(blocksJson);
      if (!Array.isArray(blocks)) return null;
      const exerciseIds = new Set<string>();
      for (const b of blocks) {
        const items = Array.isArray(b?.items) ? b.items : [];
        for (const item of items) {
          if (typeof item?.exerciseId === 'string' && item.exerciseId) {
            exerciseIds.add(item.exerciseId);
          }
        }
      }
      const oneSideIds = new Set<string>();
      if (exerciseIds.size > 0) {
        const exRows = await prisma.exercise.findMany({
          where: { id: { in: Array.from(exerciseIds) } },
          select: { id: true, sides: true, unilateral: true },
        });
        for (const ex of exRows) {
          const eff =
            ex.sides === 'together' || ex.sides === 'alternating' || ex.sides === 'one-side'
              ? ex.sides
              : ex.unilateral
                ? 'one-side'
                : 'together';
          if (eff === 'one-side') oneSideIds.add(ex.id);
        }
      }
      let total = 0;
      for (const b of blocks) {
        const items = Array.isArray(b?.items) ? b.items : [];
        for (const item of items) {
          const sets = typeof item?.sets === 'number' && Number.isFinite(item.sets) ? Math.max(0, Math.trunc(item.sets)) : 0;
          const isPrescription =
            item?.sourceSet != null ||
            item?.programLoadPct != null ||
            item?.setTargets != null ||
            item?.targetSeconds != null;
          const perSide =
            typeof item?.perSide === 'boolean'
              ? item.perSide
              : Boolean(typeof item?.exerciseId === 'string' && oneSideIds.has(item.exerciseId) && !isPrescription);
          total += sets * (perSide ? 2 : 1);
        }
      }
      return total > 0 ? total : null;
    } catch {
      return null;
    }
  };

  const loadPausedWorkoutForUser = async (userId: string): Promise<PausedWorkoutSummary | null> => {
    if (!userId) return null;
    const paused = await prisma.workoutSession.findFirst({
      where: {
        userId,
        completedAt: null,
        pausedAt: { not: null },
        ...LIVE_SESSION,
      },
      orderBy: [{ pausedAt: 'desc' }, { startedAt: 'desc' }],
      include: {
        template: { select: { id: true, name: true, blocksJson: true } },
        setLogs: {
          where: { deletedAtMs: null },
          select: { id: true, exerciseId: true },
        },
      },
    });
    if (!paused || !paused.pausedAt) return null;
    const exerciseId = paused.pausedExerciseId ?? paused.setLogs[paused.setLogs.length - 1]?.exerciseId ?? null;
    const exercise = exerciseId
      ? await prisma.exercise.findUnique({ where: { id: exerciseId }, select: { name: true } })
      : null;
    return {
      sessionId: paused.id,
      userId: paused.userId,
      templateId: paused.templateId ?? null,
      templateName: paused.template?.name ?? null,
      pausedAt: paused.pausedAt.toISOString(),
      stepIndex: paused.pausedStepIndex ?? null,
      totalSteps: await countTemplateSteps(paused.template?.blocksJson),
      exerciseId,
      exerciseName: exercise?.name ?? null,
      setsLogged: paused.setLogs.length,
    };
  };

  router.get('/state', async (_req, res, next) => {
    try {
      const [users, exercises, templates] = await Promise.all([
        prisma.user.findMany({
          where: { deletedAt: null },
          select: PUBLIC_USER_SELECT,
          orderBy: { createdAt: 'asc' },
        }),
        getExercisesCatalog(),
        // Archived routines included (each has archivedAt): clients built before archiving keep
        // seeing them, and newer ones filter. lastCompletedAt feeds the "Recently done" sort.
        listWorkoutTemplates({ archived: 'include', sort: 'newest' }),
      ]);
      const currentUid = sessionCoordinator.getState().activeUserId || users[0]?.id || '';
      if (currentUid) {
        const paused = await loadPausedWorkoutForUser(currentUid);
        sessionCoordinator.setPausedWorkout(paused);
      }
      res.json({
        serverMode: getServerMode(),
        sessionState: sessionCoordinator.getState(),
        daemonConnected: bridge.isDaemonConnected(),
        tonalSyncConnected: bridge.isTonalSyncConnected?.() ?? false,
        experimentalModesEnabled: getExperimentalModesEnabled(),
        // The modes a routine saved here may use (WorkoutItemSchema), combined ones included: the routine builder
        // offers an experimental mode only if it is listed.
        routineModes: [...RESISTANCE_MODES, ...COMPOSITE_MODES],
        users,
        exercises,
        templates: templates.map((t) => ({
          ...t,
          blocks: (() => {
            try {
              const parsed = JSON.parse(t.blocksJson);
              return Array.isArray(parsed) ? parsed : [];
            } catch {
              return [];
            }
          })(),
          scheduleDays: parseScheduleDays(t.scheduleDays),
        })),
        heartRate: liveHeartRate.getFresh(),
      });
    } catch (err) {
      next(err);
    }
  });

  // Live Heart Rate Ingest & Query (for wearables / companion bridges)
  const HeartRateIngestSchema = z.object({
    bpm: z.number().min(25).max(250),
    source: z.string().trim().max(32).optional(),
    sensorName: z.string().trim().max(80).nullable().optional(),
    userId: z.string().trim().max(120).nullable().optional(),
    maxHr: z.number().int().min(110).max(230).optional(),
  });

  router.get('/heart-rate', (_req, res) => {
    res.json({
      heartRate: liveHeartRate.getFresh(),
      zones: liveHeartRate.getFreshZones(),
    });
  });

  router.post('/heart-rate', (req, res, next) => {
    try {
      const parsed = HeartRateIngestSchema.parse(req.body);
      const snapshot = liveHeartRate.record(parsed.bpm, {
        source: parsed.source ?? 'api',
        sensorName: parsed.sensorName ?? null,
        userId: parsed.userId ?? sessionCoordinator.getState().activeUserId ?? null,
        maxHr: parsed.maxHr,
      });
      if (!snapshot) {
        return res.status(400).json({ error: 'Invalid bpm (must be 25..250)' });
      }
      bridge.broadcastToClients({ type: 'heart_rate', heartRate: snapshot });
      res.json({ ok: true, heartRate: snapshot });
    } catch (err) {
      next(err);
    }
  });

  router.delete('/heart-rate', (_req, res) => {
    liveHeartRate.clear();
    bridge.broadcastToClients({ type: 'heart_rate', heartRate: null });
    res.json({ ok: true });
  });

  // Users
  router.get('/users', async (_req, res, next) => {
    try {
      const users = await prisma.user.findMany({
        where: { deletedAt: null },
        select: PUBLIC_USER_SELECT,
        orderBy: { createdAt: 'asc' },
      });
      res.json(users);
    } catch (err) {
      next(err);
    }
  });

  router.post('/users', async (req, res, next) => {
    try {
      const parsed = CreateUserSchema.parse(req.body);
      const user = await prisma.user.create({
        data: { ...parsed, weekStart: parsed.weekStart ?? undefined },
        select: PUBLIC_USER_SELECT,
      });
      bridge.broadcastToClients({ type: 'users_updated' });
      res.status(201).json(user);
    } catch (err) {
      next(err);
    }
  });

  router.patch('/users/:id', async (req, res, next) => {
    try {
      const parsed = UpdateUserSchema.parse(req.body);
      const existing = await prisma.user.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { id: true },
      });
      if (!existing) {
        res.status(404).json({ error: 'User not found' });
        return;
      }
      const user = await prisma.user.update({
        where: { id: req.params.id },
        data: { ...parsed, weekStart: parsed.weekStart ?? undefined },
        select: PUBLIC_USER_SELECT,
      });
      bridge.broadcastToClients({ type: 'user_updated', user });
      res.json(user);
    } catch (err) {
      next(err);
    }
  });

  router.delete('/users/:id', async (req, res, next) => {
    try {
      const existing = await prisma.user.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { id: true },
      });
      if (!existing) {
        res.status(404).json({ error: 'User not found' });
        return;
      }
      const total = await prisma.user.count({ where: { deletedAt: null } });
      if (total <= 1) {
        res.status(400).json({ error: 'Cannot delete the last user profile' });
        return;
      }
      const now = new Date();
      await prisma.$transaction([
        prisma.user.update({
          where: { id: req.params.id },
          data: { deletedAt: now },
        }),
        prisma.workoutTemplate.updateMany({
          where: { userId: req.params.id, deletedAt: null },
          data: { deletedAt: now },
        }),
        prisma.friend.updateMany({
          where: { userId: req.params.id, deletedAt: null },
          data: { deletedAt: now },
        }),
      ]);
      const deletingWorkInLifter = sessionCoordinator.getState().partnerModeEnabled;
      sessionCoordinator.removeWorkInParticipant(req.params.id);
      if (sessionCoordinator.getState().activeUserId === req.params.id) {
        await sessionCoordinator.selectFallbackIfMissing(prisma, () => {
          if (deletingWorkInLifter) bridge.sendToDaemon({ type: 'reset_reps' });
        });
      }
      bridge.broadcastToClients({ type: 'users_updated' });
      res.json({ ok: true });
    } catch (err) {
      next(err);
    }
  });

  router.get('/users/:id/demo-pip', (req, res) => {
    res.json({ enabled: getDemoPipEnabled(req.params.id) });
  });

  router.patch('/users/:id/demo-pip', async (req, res, next) => {
    try {
      const schema = z.object({ enabled: z.boolean() });
      const { enabled } = schema.parse(req.body ?? {});
      const existing = await prisma.user.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { updatedAt: true },
      });
      if (!existing) {
        res.status(404).json({ error: 'User not found' });
        return;
      }
      const saved = setDemoPipEnabled(req.params.id, enabled);
      // The setting syncs with the profile: moving its revision (after the write, so a pull never
      // reads the new revision with the old value) puts it in kiosks' delta pulls and makes it win
      // last-write-wins over an older kiosk push. Strictly forward, also within the same millisecond
      // or after the server's clock steps back.
      const { count } = await prisma.user.updateMany({
        where: { id: req.params.id, deletedAt: null },
        data: { updatedAt: new Date(Math.max(Date.now(), existing.updatedAt.getTime() + 1)) },
      });
      if (count === 0) {
        res.status(404).json({ error: 'User not found' });
        return;
      }
      bridge.broadcastToClients({
        type: 'demo_pip_updated',
        userId: req.params.id,
        // Read again: another change may have been stored while the revision was being written.
        enabled: getDemoPipEnabled(req.params.id),
      });
      res.json({ enabled: saved });
    } catch (err) {
      next(err);
    }
  });

  // Workout Screen layout (per profile), with its own revision: sync merges it by that, newer wins, and a
  // change sets screenPrefsChangedAt so kiosks pull it; the kiosk applies it once the weight is off.
  // Unknown cards and modes pass through untouched. Mirrored by the kiosk's embedded API for standalone mode.
  router.get('/users/:id/screen-prefs', async (req, res, next) => {
    try {
      const user = await prisma.user.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { screenPrefsJson: true },
      });
      if (!user) {
        res.status(404).json({ error: 'User not found' });
        return;
      }
      // null = never set (the Companion shows today's screen); a reset is stored as {"v":1,"cards":{}}.
      res.json({ screenPrefs: readStoredScreenPrefs(user.screenPrefsJson) });
    } catch (err) {
      next(err);
    }
  });

  router.patch('/users/:id/screen-prefs', async (req, res, next) => {
    try {
      const { screenPrefs } = z.object({ screenPrefs: ScreenPrefsSchema }).parse(req.body ?? {});
      // Compare-and-set on the layout revision and the profile's updatedAt, so two requests at once each get
      // their own, later revision, and a profile edit landing between the read and the write isn't wound back
      // (updatedAt is written back as read): either makes this retry on a fresh read.
      for (let attempt = 0; attempt < 8; attempt += 1) {
        const existing = await prisma.user.findFirst({
          where: { id: req.params.id, deletedAt: null },
          select: { screenPrefsUpdatedAtMs: true, updatedAt: true },
        });
        if (!existing) {
          res.status(404).json({ error: 'User not found' });
          return;
        }
        const previous = existing.screenPrefsUpdatedAtMs;
        // The profile's updatedAt is kept: a layout write must not win profile last-writer-wins over a kiosk's
        // later, still unsent edit of the profile's other fields. screenPrefsChangedAt brings it into the next
        // delta pull instead.
        const { count } = await prisma.user.updateMany({
          where: { id: req.params.id, deletedAt: null, screenPrefsUpdatedAtMs: previous, updatedAt: existing.updatedAt },
          data: {
            screenPrefsJson: JSON.stringify(screenPrefs),
            screenPrefsUpdatedAtMs: nextScreenPrefsRevision(previous),
            screenPrefsChangedAt: new Date(),
            updatedAt: existing.updatedAt,
          },
        });
        if (count === 1) {
          bridge.broadcastToClients({ type: 'screen_prefs_updated', userId: req.params.id, screenPrefs });
          res.json({ screenPrefs });
          return;
        }
      }
      res.status(409).json({ error: 'Workout Screen settings changed at the same time; try again' });
    } catch (err) {
      next(err);
    }
  });

  // Exercises
  router.get('/exercises', async (req, res, next) => {
    try {
      const muscleGroup =
        typeof req.query.muscleGroup === 'string' ? req.query.muscleGroup : undefined;
      const accessory =
        typeof req.query.accessory === 'string' ? req.query.accessory : undefined;
      const unilateral =
        req.query.unilateral === 'true'
          ? true
          : req.query.unilateral === 'false'
            ? false
            : undefined;
      const exercises = await getExercisesCatalog({ muscleGroup, accessory, unilateral });
      res.json(exercises);
    } catch (err) {
      next(err);
    }
  });

  router.patch('/exercises/:id/media', async (req, res, next) => {
    try {
      const schema = z.object({
        mediaUrl: SafeMediaUrlSchema.nullable(),
      });
      const { mediaUrl } = schema.parse(req.body);
      const updated = await prisma.$transaction(async tx => {
        const exercise = await tx.exercise.findUniqueOrThrow({ where: { id: req.params.id } });
        if (exercise.videoPackMediaUrl && exercise.videoPackMediaUrl === mediaUrl) return exercise;
        return tx.exercise.update({
          where: { id: exercise.id }, data: { mediaUrl, videoPackMediaUrl: null },
        });
      });
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.json(toApiExerciseRow(updated));
    } catch (err) {
      next(err);
    }
  });

  /** REST answer for an exercise write the service refused (anything else goes to the error handler). */
  const sendExerciseWriteError = (res: Response, err: unknown): boolean => {
    if (!(err instanceof ExerciseWriteError)) return false;
    res.status(err.status).json({ error: err.message });
    return true;
  };

  // Cross-process notification for local MCP stdio writes when sharing the SQLite database.
  router.post('/programs/notify-updated', (_req, res) => {
    bridge.broadcastToClients({ type: 'templates_updated' });
    res.json({ ok: true });
  });

  router.post('/exercises/notify-updated', (_req, res) => {
    bridge.broadcastToClients({ type: 'exercises_updated' });
    res.json({ ok: true });
  });

  // A POST for a name that exists replaces that row (as before); see createExercise.
  router.post('/exercises', async (req, res, next) => {
    try {
      const created = await createExercise(CreateExerciseSchema.parse(req.body), { onNameTaken: 'replace' });
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.status(201).json(toApiExerciseRow(created));
    } catch (err) {
      if (!sendExerciseWriteError(res, err)) next(err);
    }
  });

  router.patch('/exercises/:id', async (req, res, next) => {
    try {
      const updated = await updateExercise(req.params.id, UpdateExerciseSchema.parse(req.body));
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.json(toApiExerciseRow(updated));
    } catch (err) {
      if (!sendExerciseWriteError(res, err)) next(err);
    }
  });

  router.delete('/exercises/:id', async (req, res, next) => {
    try {
      const exerciseId = req.params.id;
      // Checks and soft-delete share one transaction so a routine saved
      // concurrently can't land between the check and the write. (Prisma opens
      // SQLite interactive transactions with BEGIN IMMEDIATE, so other writers
      // wait until this one commits.)
      const refusal = await prisma.$transaction(
        async (tx): Promise<{ status: number; body: Record<string, unknown> } | null> => {
          const existing = await tx.exercise.findFirst({
            where: { id: exerciseId, deletedAt: null },
            select: { id: true },
          });
          if (!existing) {
            return { status: 404, body: { error: 'Exercise not found' } };
          }
          // Only live sets block it. A deleted set (or one in a deleted workout) stays stored so sync
          // tells every device, and keeps pointing at the soft-deleted exercise row, which stays too.
          const usageCount = await tx.setLog.count({ where: { exerciseId, ...LIVE_SET } });
          if (usageCount > 0) {
            return { status: 409, body: { error: `Cannot delete exercise with ${usageCount} logged sets.` } };
          }
          // Routines reference exercises by id inside blocksJson; deleting one would
          // silently drop that step from every routine that uses it. Every live routine is
          // parsed (no text pre-filter): a JSON-escaped id wouldn't match a substring search.
          const candidates = await tx.workoutTemplate.findMany({
            where: { deletedAt: null },
            select: { id: true, name: true, blocksJson: true },
            orderBy: { name: 'asc' },
          });
          const usedBy = candidates
            .filter((t) => jsonReferencesExercise(t.blocksJson, exerciseId))
            .map((t) => ({ id: t.id, name: t.name }));
          if (usedBy.length > 0) {
            const one = usedBy.length === 1;
            return {
              status: 409,
              body: {
                error: `Cannot delete exercise: used by ${one ? 'routine' : 'routines'} ${usedBy
                  .map((t) => `"${t.name}"`)
                  .join(', ')}. Remove it from ${one ? 'that routine' : 'those routines'} first.`,
                templates: usedBy,
              },
            };
          }
          // A queued workout (e.g. from MCP) carries its own copy of the blocks, so it
          // still uses the exercise after its routine changes. It lives in memory and,
          // until the kiosk acknowledges it, in AppSetting; check both.
          const queuedRow = await tx.appSetting.findUnique({
            where: { key: 'pending_queued_workout' },
            select: { value: true },
          });
          const inMemoryQueued = sessionCoordinator.getState().queuedWorkout;
          const queuedRaw = [queuedRow?.value, inMemoryQueued ? JSON.stringify(inMemoryQueued) : undefined].find(
            (raw): raw is string =>
              raw !== undefined &&
              jsonReferencesExercise(raw, exerciseId, (parsed) => (parsed as { blocks?: unknown }).blocks)
          );
          if (queuedRaw !== undefined) {
            let queued: { templateId?: unknown; templateName?: unknown } = {};
            try {
              queued = JSON.parse(queuedRaw) ?? {};
            } catch {
              // Unreadable payload: still refuse, just without a name.
            }
            const name = typeof queued.templateName === 'string' ? queued.templateName : null;
            return {
              status: 409,
              body: {
                error: `Cannot delete exercise: used by the queued workout${name ? ` "${name}"` : ''}. Start or dismiss it first.`,
                queuedWorkout: {
                  templateId: typeof queued.templateId === 'string' ? queued.templateId : null,
                  templateName: name,
                },
              },
            };
          }
          await tx.exercise.update({
            where: { id: exerciseId },
            data: { deletedAt: new Date() },
          });
          return null;
        }
      );
      if (refusal) {
        res.status(refusal.status).json(refusal.body);
        return;
      }
      bridge.broadcastToClients({ type: 'exercises_updated' });
      res.json({ ok: true });
    } catch (err) {
      next(err);
    }
  });

  router.post('/program-library/import', (req, res) =>
    importCatalog(req, res, undefined, () => bridge.broadcastToClients({ type: 'exercises_updated' })));
  router.get('/program-library/workouts', (_req, res) => { res.json(programWorkouts()); });
  router.post('/program-library/workouts', async (req, res, next) => {
    try {
      const template = await standaloneWorkout(req.body);
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.json(template);
    } catch (err) {
      if (err instanceof InvalidProgram) res.status(400).json({ error: err.message });
      else next(err);
    }
  });

  router.route('/program-library/shelf')
    .get(async (req, res, next) => {
      try {
        const shelf = await programShelf(z.string().min(1).max(128).parse(req.query.userId));
        if (!shelf) return res.sendStatus(404);
        res.json(shelf);
      } catch (err) { next(err); }
    })
    .post(async (req, res, next) => {
      try {
        const shelf = await programShelf(z.string().min(1).max(128).parse(req.query.userId), editSchema.parse(req.body));
        if (!shelf) return res.sendStatus(404);
        bridge.broadcastToClients({ type: 'program_shelf_updated' });
        res.json(shelf);
      } catch (err) { next(err); }
    });
  router.get('/program-library/movements', async (_req, res, next) => {
    try {
      const rows = z.array(z.object({ program_id: z.string(), names: z.string() }))
        .parse(await readProgramLibrary(undefined, undefined, true));
      res.json(Object.fromEntries(rows.map(row => [row.program_id, row.names])));
    } catch (err) { next(err); }
  });
  router.get('/program-library', async (req, res, next) => {
    try {
      const key = z.string().min(1).max(128).optional();
      res.json(await readProgramLibrary(key.parse(req.query.id), key.parse(req.query.workoutId)));
    } catch (err) { next(err); }
  });

  router.get('/programs', async (req, res, next) => {
    try {
      res.json(await listPrograms(programInput.shape.userId.parse(req.query.userId)));
    } catch (err) { next(err); }
  });

  router.post('/programs', async (req, res, next) => {
    try {
      const program = req.body?.action ? await changeProgram(req.body) : req.body?.libraryId != null ? await enrollLibraryProgram(req.body) : await createProgram(req.body);
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.status(201).json(program);
    } catch (err) {
      if (err instanceof InvalidProgram) res.status(400).json({ error: err.message });
      else next(err);
    }
  });

  router.delete('/programs/:id', async (req, res, next) => {
    try {
      // A revision that is empty or not a number is refused, never read as "none given".
      const raw = req.query.revision;
      // Checked before converting: Number() throws on some objects the query parser can make.
      const revision = typeof raw === 'string' && /^\d+$/.test(raw) ? Number(raw) : undefined;
      if (raw !== undefined && !Number.isSafeInteger(revision)) {
        res.status(400).json({ error: 'Invalid revision' });
        return;
      }
      const deleted = await deleteProgram({
        userId: req.query.userId, programId: req.params.id, revision,
      });
      if (!deleted) {
        res.status(404).json({ error: 'Program not found' });
        return;
      }
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.json({ deleted: true });
    } catch (err) {
      if (err instanceof InvalidProgram) res.status(400).json({ error: err.message });
      else next(err);
    }
  });

  // Templates
  // ?archived=exclude|only|include (default include, as before archiving existed: older clients
  // still list every routine) and ?sort=newest|recent|name (default newest = created, newest first).
  router.get('/templates', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : undefined;
      const archived = parseArchivedFilter(req.query.archived, 'include');
      const sort = parseRoutineSort(req.query.sort);
      if (!archived || !sort) {
        res.status(400).json({
          error: 'Invalid query: archived must be exclude, only or include; sort must be newest, recent or name',
        });
        return;
      }
      const templates = await listWorkoutTemplates({ userId, archived, sort });
      res.json(
        templates.map((t) => ({
          ...t,
          blocks: (() => {
            try {
              const parsed = JSON.parse(t.blocksJson);
              return Array.isArray(parsed) ? parsed : [];
            } catch {
              return [];
            }
          })(),
          scheduleDays: parseScheduleDays(t.scheduleDays),
        }))
      );
    } catch (err) {
      next(err);
    }
  });

  router.post('/templates', async (req, res, next) => {
    try {
      const parsed = CreateTemplateSchema.parse(req.body);
      const created = await createCustomWorkoutTemplate(parsed);
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.status(201).json({
        ...created,
        blocks: JSON.parse(created.blocksJson),
        scheduleDays: parseScheduleDays(created.scheduleDays),
      });
    } catch (err) {
      next(err);
    }
  });

  router.put('/templates/:id', async (req, res, next) => {
    try {
      const parsed = UpdateTemplateSchema.parse(req.body);
      const updated = await updateCustomWorkoutTemplate({
        templateId: req.params.id,
        ...parsed,
      });
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.json({
        ...updated,
        blocks: JSON.parse(updated.blocksJson),
        scheduleDays: parseScheduleDays(updated.scheduleDays),
      });
    } catch (err) {
      if (err instanceof ProgramTargetsEditError) {
        res.status(409).json({ error: err.message });
        return;
      }
      next(err);
    }
  });

  router.delete('/templates/:id', async (req, res, next) => {
    try {
      const existing = await prisma.workoutTemplate.findFirst({
        where: { id: req.params.id, deletedAt: null },
        select: { id: true },
      });
      if (!existing) {
        res.status(404).json({ error: 'Template not found' });
        return;
      }
      await prisma.workoutTemplate.update({
        where: { id: req.params.id },
        data: { deletedAt: new Date() },
      });
      bridge.broadcastToClients({ type: 'templates_updated' });
      res.json({ status: 'deleted', id: req.params.id });
    } catch (err) {
      next(err);
    }
  });

  // Archive hides a routine from the main list without deleting it; unarchive brings it back.
  for (const [action, archived] of [
    ['archive', true],
    ['unarchive', false],
  ] as const) {
    router.post(`/templates/:id/${action}`, async (req, res, next) => {
      try {
        const updated = await setTemplateArchived(req.params.id, archived);
        if (!updated) {
          res.status(404).json({ error: 'Template not found' });
          return;
        }
        bridge.broadcastToClients({ type: 'templates_updated' });
        // With lastCompletedAt, like the list and the kiosk's embedded API.
        const lastCompleted = await lastCompletedByTemplate([updated.id]);
        res.json({
          ...updated,
          blocks: JSON.parse(updated.blocksJson),
          scheduleDays: parseScheduleDays(updated.scheduleDays),
          lastCompletedAt: lastCompleted.get(updated.id) ?? null,
        });
      } catch (err) {
        next(err);
      }
    });
  }

  // Queueing an archived routine works and leaves it archived (it is still reachable from the
  // Archived view); the queue carries its own copy of the blocks.
  router.post('/templates/:id/queue', async (req, res, next) => {
    try {
      const template = await prisma.workoutTemplate.findFirst({
        where: { id: req.params.id, deletedAt: null },
      });
      if (!template) {
        res.status(404).json({ error: 'Template not found' });
        return;
      }
      const rawUserId = typeof req.body?.userId === 'string' ? req.body.userId.trim() : '';
      const userId = rawUserId || template.userId;
      const userExists = await prisma.user.findFirst({
        where: { id: userId, deletedAt: null },
        select: { id: true },
      });
      if (!userExists) {
        res.status(404).json({ error: `User not found: ${userId}` });
        return;
      }
      const queued = await queueWorkoutForSession({ userId, templateId: template.id });
      res.json({ status: 'queued', ...queued });
    } catch (err) {
      next(err);
    }
  });

  // Sessions & Set Logging
  router.get('/sessions', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : undefined;
      const sessions = await prisma.workoutSession.findMany({
        where: { ...LIVE_SESSION, ...(userId ? { userId } : {}) },
        orderBy: { startedAt: 'desc' },
        take: 25,
        include: {
          template: { select: { name: true } },
          setLogs: {
            where: { deletedAtMs: null },
            include: { exercise: { select: { name: true, muscleGroup: true, accessory: true } } },
            orderBy: { timestamp: 'asc' },
          },
        },
      });
      res.json(
        sessions.map((s) => ({
          ...s,
          programClocks: undefined,
          heartRateSummary: parseHeartRateSummaryJson(s.heartRateSummaryJson),
        }))
      );
    } catch (err) {
      next(err);
    }
  });

  router.post('/sessions', async (req, res, next) => {
    try {
      const parsed = CreateSessionSchema.parse(req.body);
      const userExists = await prisma.user.findFirst({
        where: { id: parsed.userId, deletedAt: null },
        select: { id: true },
      });
      if (!userExists) {
        res.status(404).json({ error: `User not found: ${parsed.userId}` });
        return;
      }
      if (parsed.templateId) {
        const tplExists = await prisma.workoutTemplate.findFirst({
          where: { id: parsed.templateId, deletedAt: null },
          select: { id: true },
        });
        if (!tplExists) {
          res.status(404).json({ error: `Template not found: ${parsed.templateId}` });
          return;
        }
      }
      const supportsTargets = req.get('X-Swonal-Program-Targets') === '1';
      const session = await prisma.$transaction(async tx => {
        if (parsed.templateId && !supportsTargets) {
          const template = await tx.workoutTemplate.findUnique({ where: { id: parsed.templateId } });
          if (template && requiresProgramTargetsJson(template.blocksJson)) return null;
        }
        const programClocks = parsed.templateId ? await programClock(tx) : null;
        return tx.workoutSession.create({
          data: { userId: parsed.userId, templateId: parsed.templateId ?? null, programClocks },
        });
      });
      if (!session) {
        res.status(409).json({ error: PROGRAM_TARGETS_TRAINER_NOTICE });
        return;
      }
      sessionCoordinator.setActiveUser(parsed.userId);
      sessionCoordinator.setActiveSession(session.id);
      res.status(201).json({ ...session, programClocks: undefined });
    } catch (err) {
      next(err);
    }
  });

  router.post('/sessions/:id/sets', async (req, res, next) => {
    try {
      const parsed = LogSetSchema.parse(req.body);
      if (req.body.nextStep?.programLoadPct != null && !parsed.nextStep) {
        // Never substitute the outgoing lifter's load for an invalid program step.
        res.status(400).json({ error: 'Invalid next program step' });
        return;
      }
      const session = await prisma.workoutSession.findFirst({
        where: { id: req.params.id, ...LIVE_SESSION },
      });
      if (!session) {
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      // SetLog.userId has no foreign key, so every explicitly supplied lifter (the session owner
      // included) must be a live profile before anything is written. An omitted one falls back below.
      const isLiveUser = async (id: string) =>
        (await prisma.user.findFirst({ where: { id, deletedAt: null }, select: { id: true } })) !== null;
      if (parsed.userId && !(await isLiveUser(parsed.userId))) {
        res.status(400).json({ error: 'Unknown userId for this set' });
        return;
      }

      const activeState = sessionCoordinator.getState();
      // The coordinator's active user only lifts in the coordinator's active session; a set posted
      // to any other session without a userId belongs to that session's owner. So does one whose
      // active user (set over the WebSocket, unchecked) is empty or isn't a live profile, and one
      // whose active user only became active by queueing their next workout (queueWorkout switches
      // the active user; the kiosk's queue doesn't), unless they're a work-in partner. A lifter
      // chosen deliberately (set active, partner mode) does lift in the active session.
      let coordinatorUserId =
        activeState.activeSessionId === session.id && activeState.activeUserId ? activeState.activeUserId : null;
      if (
        coordinatorUserId &&
        coordinatorUserId !== session.userId &&
        sessionCoordinator.isActiveUserFromQueue() &&
        !(activeState.partnerModeEnabled && activeState.partnerUserIds.includes(coordinatorUserId))
      ) {
        coordinatorUserId = null;
      }
      if (coordinatorUserId && coordinatorUserId !== session.userId && !(await isLiveUser(coordinatorUserId))) {
        coordinatorUserId = null;
      }
      const effectiveUserId = parsed.userId || coordinatorUserId || session.userId;
      const assisted = assistedColumns(parsed.weightLb, parsed.repsCompleted, parsed);
      const volumeLb = setVolumeLb(parsed.weightLb, parsed.repsCompleted, assisted.assistedReps, assisted.assistedVolumeLb);

      // The set and the workout total in one transaction, the total summed from the live sets: a
      // sync push that re-totals the workout can't land between them and count the set twice, and a
      // workout deleted meanwhile takes no set.
      const written = await prisma.$transaction(async (tx) => {
        const live = await tx.workoutSession.findFirst({ where: { id: session.id, ...LIVE_SESSION }, select: { id: true } });
        if (!live) return null;
        const created = await tx.setLog.create({
          data: {
            sessionId: session.id,
            exerciseId: parsed.exerciseId,
            setNumber: parsed.setNumber,
            mode: parsed.mode,
            modifierPct: parsed.modifierPct,
            weightLb: parsed.weightLb,
            repsCompleted: parsed.repsCompleted,
            volumeLb,
            ...assisted,
            rpe: parsed.rpe ?? null,
            ...setPlanColumns(parsed),
            userId: effectiveUserId,
          },
        });
        await recomputeSessionVolume(tx, session.id);
        return { setLog: created, updatedSession: await tx.workoutSession.findUniqueOrThrow({ where: { id: session.id } }) };
      });
      if (!written) {
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      const { setLog, updatedSession } = written;

      // Evaluate PR (a set with no completed reps or zero resistance can't set a record) against the
      // lifter's live record before this set: the stored one only goes up, so a deleted or lowered
      // set would hide a real best.
      const oneRepMaxEst = estimateOneRepMaxLb(parsed.weightLb, parsed.repsCompleted);
      const [before] = await liveRecords(prisma, effectiveUserId, [parsed.exerciseId], setLog.id);
      const newPr =
        parsed.repsCompleted >= 1 &&
        parsed.weightLb > 0 &&
        oneRepMaxEst > 0 &&
        (!before || parsed.weightLb > before.maxWeightLb || oneRepMaxEst > before.oneRepMaxEst);
      // The stored record (synced, merged with MAX) is raised when this set beats it.
      const existingPr = await prisma.personalRecord.findUnique({
        where: {
          userId_exerciseId: {
            userId: effectiveUserId,
            exerciseId: parsed.exerciseId,
          },
        },
      });

      if (
        parsed.repsCompleted >= 1 &&
        parsed.weightLb > 0 &&
        oneRepMaxEst > 0 &&
        (!existingPr ||
          parsed.weightLb > existingPr.maxWeightLb ||
          oneRepMaxEst > existingPr.oneRepMaxEst)
      ) {
        await prisma.personalRecord.upsert({
          where: {
            userId_exerciseId: {
              userId: effectiveUserId,
              exerciseId: parsed.exerciseId,
            },
          },
          update: {
            maxWeightLb: Math.max(parsed.weightLb, existingPr?.maxWeightLb ?? 0),
            oneRepMaxEst: Math.max(oneRepMaxEst, existingPr?.oneRepMaxEst ?? 0),
          },
          create: {
            userId: effectiveUserId,
            exerciseId: parsed.exerciseId,
            maxWeightLb: parsed.weightLb,
            oneRepMaxEst,
          },
        });
      }

      if (parsed.restSeconds > 0) {
        sessionCoordinator.setRestTimerFor(session.id, Date.now() + parsed.restSeconds * 1000);
      }

      // Partner "Work In" rotation: swap active lifter and load their working weight
      let partnerRotation: {
        rotatedToUserId: string;
        targetWeightLb: number;
      } | null = null;
      // A rotation this set made that was overtaken while the partner's best was looked up (see below): no
      // weight went out for it, but it still stands, so the logging client must not load the next step either.
      let partnerRotationSuperseded = false;
      // A set that makes no rotation while Work-In is on (a duplicate log of a set that already rotated, another
      // lifter's, or one logged to another session): the partner's turn may already be loaded, so the logging
      // client must not load its next step over it.
      let partnerTurnHeld = false;

      // Rotate only for the active lifter's set in the active session, read now, after the writes above yielded:
      // a set logged to another or an older session, or by a lifter who isn't (or is no longer) the active one,
      // must not rotate the shared lifter or load a weight for them.
      const rotationState = sessionCoordinator.getState();
      const activeLiftersSet =
        rotationState.partnerModeEnabled &&
        rotationState.partnerUserIds.length >= 2 &&
        rotationState.activeSessionId === session.id &&
        effectiveUserId === rotationState.activeUserId;
      // Side 1 of a one-side move's set keeps the lifter's turn: they do Side 2 before Work-In hands over, so
      // each partner trains both sides (the rotation comes after Side 2). Their turn, so nothing is held either.
      const keepsTurn = keepsWorkInTurn(setLog.side);
      if (activeLiftersSet && !keepsTurn) {
        // End the outgoing set before the load lookup yields to the next lifter.
        bridge.sendToDaemon({ type: 'reset_reps' });
        const nextState = sessionCoordinator.rotatePartner();
        // This rotation supersedes any older one's weight, held or still being looked up.
        const rotationToken = rotationWeightHold.beginRotation();
        const nextUserId = nextState.activeUserId;
        // Who and what this rotation's weight is for, captured before the lookup yields: another client can pick a
        // lifter, or another log rotate again or a finish end the session, before it returns.
        const rotationScope = {
          userId: nextState.activeUserId ?? null,
          sessionId: nextState.activeSessionId ?? null,
          partnerUserIds: nextState.partnerUserIds,
        };
        // A client's set_weight forwarded to the daemon during the lookup is newer than this rotation's weight.
        const otherSetWeightsAtRotation = rotationWeightHold.otherSetWeightRevision();
        // A daemon socket close during the lookup: the weight was made for a link that's gone.
        const daemonLinkAtRotation = rotationWeightHold.daemonLinkRevision();
        // The partner's best on an exercise, from their live sets, so an edited or deleted set (History, sync) can't
        // raise it. Each exercise is looked up once. A lookup that fails is logged and noted, never thrown: the set is
        // saved and the partner rotated by then, so failing the log would leave the client unadvanced, and a retry
        // would save the set twice.
        const next = parsed.nextStep;
        let partnerOneRepMax: number | undefined;
        const partnerMaxLbs = new Map<string, number | null>();
        const failedLookups = new Set<string>();
        // The looked-up exercises done off the Tonal: their rotation load is the motor's lowest weight (rotationLoad).
        const offTonalExercises = new Set<string>();
        // The exercises whose place couldn't be read (so not known to be done on the Tonal).
        const placeUnknown = new Set<string>();
        const lookUpPartnerMax = async (exerciseId: string): Promise<void> => {
          if (partnerMaxLbs.has(exerciseId) || failedLookups.has(exerciseId)) return;
          let placeRead = false;
          try {
            const exercise = await prisma.exercise.findUnique({ where: { id: exerciseId }, select: { place: true } });
            placeRead = true;
            if (exercise?.place === 'off-tonal') {
              offTonalExercises.add(exerciseId);
              partnerMaxLbs.set(exerciseId, null);
              return;
            }
            if (next?.programLoadPct != null && next.exerciseId === exerciseId) {
              const [record] = await liveRecords(prisma, nextUserId, [exerciseId]);
              partnerMaxLbs.set(exerciseId, record?.maxWeightLb ?? null);
              partnerOneRepMax = record?.oneRepMaxEst;
            } else {
              partnerMaxLbs.set(exerciseId, await workingMaxWeightLb(prisma, nextUserId, exerciseId));
            }
          } catch (err) {
            console.warn(`[Work-In] Partner best-weight lookup failed for exercise ${exerciseId}:`, err);
            if (!placeRead) {
              placeUnknown.add(exerciseId);
              failedLookups.add(exerciseId);
            } else if (next?.programLoadPct != null && next.exerciseId === exerciseId) {
              partnerMaxLbs.set(exerciseId, null);
              partnerOneRepMax = undefined;
            } else {
              failedLookups.add(exerciseId);
            }
          }
        };
        // For the routine step the partner lifts next when it differs from this set, else for this set.
        const loggedStep = loggedLoadStep(parsed);
        // An experimental next step goes out only while the owner is opted in, which they can turn on or off during
        // any lookup (the daemon would refuse an experimental mode they've opted out of, and the previous lifter's
        // weight would stay on). So both it and the logged set are looked up, and the step is chosen only once they
        // are in, with nothing awaited between that choice and the send below.
        await lookUpPartnerMax(partnerLoadStep(parsed).exerciseId);
        if (next && isExperimentalSetMode(next.mode)) {
          await lookUpPartnerMax(next.exerciseId);
          await lookUpPartnerMax(loggedStep.exerciseId);
        }
        // A next step of another exercise whose place couldn't be read may be done off the Tonal: it gets the motor's
        // lowest weight, as one done off the Tonal does (errs light), never the logged set's weight under it.
        if (next && next.exerciseId !== loggedStep.exerciseId && placeUnknown.has(next.exerciseId)) {
          failedLookups.delete(next.exerciseId);
          partnerMaxLbs.set(next.exerciseId, null);
          offTonalExercises.add(next.exerciseId);
        }
        // A next step whose lookup failed gives way to the logged set, looked up only then.
        if (failedLookups.has(partnerLoadStep(parsed).exerciseId)) await lookUpPartnerMax(loggedStep.exerciseId);
        // The same for the logged exercise: with its place unread, the lowest weight goes out rather than none, so an
        // earlier load never stays on the motor under a move that may be done off the Tonal.
        if (placeUnknown.has(loggedStep.exerciseId)) {
          failedLookups.delete(loggedStep.exerciseId);
          partnerMaxLbs.set(loggedStep.exerciseId, null);
          offTonalExercises.add(loggedStep.exerciseId);
        }
        // Looked up above: a next step that isn't experimental is chosen (or not) whatever the opt-in. One whose lookup
        // failed gives way to the logged set; if that one's failed too, no weight goes out (below). Nor does a logged
        // set's experimental mode given way to after the owner opted out (the daemon would refuse it, and the previous
        // lifter's weight would stay on). A next step done off the Tonal goes out in standard whatever its mode
        // (rotationLoad), so the experimental gate is no reason to pass it over: it is chosen as a standard step.
        const forPartner =
          next && offTonalExercises.has(next.exerciseId)
            ? { ...parsed, nextStep: { ...next, mode: 'standard' as const, modifierPct: 0 } }
            : parsed;
        let partnerStep = partnerLoadStep(forPartner);
        let gaveWay = false;
        if (failedLookups.has(partnerStep.exerciseId)) {
          partnerStep = loggedStep;
          gaveWay = true;
        }
        // The mode a step's rotation load goes out in: standard for one done off the Tonal (rotationLoad), whatever mode
        // it was logged or planned in, so the experimental gates below never pass over (or drop) a lowest weight that
        // the daemon would take.
        const sentMode = (step: { exerciseId: string; mode: string }) =>
          offTonalExercises.has(step.exerciseId) ? 'standard' : step.mode;
        const noPartnerLoad =
          failedLookups.has(partnerStep.exerciseId) ||
          (gaveWay && isExperimentalSetMode(sentMode(partnerStep)) && !getExperimentalModesEnabled());
        const partnerMaxLb = partnerMaxLbs.get(partnerStep.exerciseId) ?? null;
        // A refused rotation weight is held and resent once the daemon's telemetry reads the weight off (see
        // RotationWeightHold).
        const rotationWeight = rotationLoad(partnerStep, partnerMaxLb, offTonalExercises.has(partnerStep.exerciseId), partnerOneRepMax);
        const partnerTargetLb = rotationWeight.weight_lb;
        // If the owner opts out of experimental modes while an experimental weight is held, the hold resends the
        // logged set's load instead (the daemon would refuse the held one, and the previous lifter's weight would stay
        // on); with no load that isn't experimental, it drops the held one.
        // (Not if the logged set's lookup failed: then the held weight is dropped.)
        const heldFallback = partnerStep.programLoadPct != null && !offTonalExercises.has(partnerStep.exerciseId)
          ? rotationLoad({ ...partnerStep, mode: 'standard', modifierPct: 0 }, null)
          : isExperimentalSetMode(sentMode(partnerStep)) && !isExperimentalSetMode(sentMode(loggedStep)) &&
          partnerMaxLbs.has(loggedStep.exerciseId)
            ? rotationLoad(loggedStep, partnerMaxLbs.get(loggedStep.exerciseId) ?? null, offTonalExercises.has(loggedStep.exerciseId))
            : undefined;
        // [exerciseId]: the exercise the weight is for, the step the partner lifts next when it was loaded for that.
        const announceRotation = (exerciseId: string) =>
          bridge.broadcastToClients({
            type: 'partner_rotated',
            userId: nextUserId,
            targetWeightLb: partnerTargetLb,
            exerciseId,
          });
        const stateNow = sessionCoordinator.getState();
        const stillThisRotation =
          (stateNow.activeUserId ?? null) === rotationScope.userId &&
          (stateNow.activeSessionId ?? null) === rotationScope.sessionId &&
          rotationWeightHold.isLatestRotation(rotationToken);
        if (!stateNow.partnerModeEnabled || stateNow.partnerUserIds !== rotationScope.partnerUserIds) {
          // The pair ended during the lookup. Its weight and announcement are no longer due.
          // The handoff already happened. The outgoing client's next step no longer owns the motor.
          partnerRotationSuperseded = true;
        } else if (!stillThisRotation || rotationWeightHold.otherSetWeightRevision() !== otherSetWeightsAtRotation) {
          // The active lifter or session changed during the lookup, a client set a weight meanwhile, or a newer
          // rotation began: this weight is no longer the active lifter's (or is older than the client's or the
          // newer rotation's, even if the lifter and session match again), so it isn't sent (or held), and whatever
          // changed it owns the weight and any held one. The rotation itself stands (it was made above), so the
          // response still says so, and the logging client loads no next step over that weight.
          partnerRotationSuperseded = true;
          if (stillThisRotation) {
            // Only a client's set_weight came in between: the partner is still the active lifter of this
            // rotation, so it is announced as usual. Clients only refresh on partner_rotated (the web client its
            // history, the kiosk its app state); none loads or shows its targetWeightLb, which here is the weight
            // this rotation would have made, not the client's that is on the motor. A changed lifter or session
            // announces itself (state_changed), and a newer rotation announces its own, so an older broadcast
            // after it would name a stale lifter out of order: those stay silent. It names the logged exercise, as
            // before next steps: no load was made for the next one, and a kiosk showing that one in Free Lift would
            // load the partner's remembered weight on it over the client's newer one.
            announceRotation(parsed.exerciseId);
          }
        } else if (noPartnerLoad) {
          // The partner's best couldn't be read for the step that goes out, nor a load for the logged set: no weight goes out
          // (the partner's turn starts on the weight the motor has), and any held one is an older lifter's. The
          // rotation stands, so the response says so and the logging client loads no next step over it; it is
          // announced for the logged exercise, as no load was made for the next one.
          rotationWeightHold.unsentRotation();
          partnerRotationSuperseded = true;
          announceRotation(parsed.exerciseId);
        } else {
          let sent = false;
          if (rotationWeightHold.daemonLinkRevision() !== daemonLinkAtRotation) {
            // The daemon socket closed during the lookup. The daemon that came back may have restarted, or anyone
            // may have set a weight while the link was down, so this weight never goes out on the new link. The
            // rotation still stands and is still announced below, so no client loads the next step on the
            // partner's turn; it is the same as a rotation weight with no link to send it on.
            rotationWeightHold.unsentRotation();
          } else if (bridge.sendToDaemon(rotationWeight)) {
            rotationWeightHold.sentRotation(rotationWeight, Date.now(), rotationScope, heldFallback);
            sent = true;
          } else {
            rotationWeightHold.unsentRotation();
          }

          partnerRotation = {
            rotatedToUserId: nextUserId,
            targetWeightLb: partnerTargetLb,
          };
          // The next step's exercise only once its weight went out: one never sent (no link, or one that closed during
          // the lookup) is announced for the logged exercise, as before next steps, so a kiosk showing the next one in
          // Free Lift doesn't take the message as leave to load the partner's remembered weight on it.
          announceRotation(sent ? partnerStep.exerciseId : parsed.exerciseId);
        }
      } else {
        const handoff = sessionCoordinator.workInHandoffSince(activeState);
        if (handoff.resetReps) bridge.sendToDaemon({ type: 'reset_reps' });
        partnerTurnHeld = handoff.holdNextLoad ||
          (rotationState.partnerModeEnabled && rotationState.partnerUserIds.length >= 2 && !(activeLiftersSet && keepsTurn));
      }

      bridge.broadcastToClients({
        type: 'set_logged',
        // Who lifted (a SetLog row carries no lifter: a Work-In partner logs into the owner's session), so no
        // client takes another lifter's set as its own lifter's.
        setLog: { ...setLog, userId: effectiveUserId },
        newPr,
        totalVolume: updatedSession.totalVolume,
      });

      void homeAssistantBus.publishSessionEvent('set_logged', {
        userId: session.userId,
        sessionId: session.id,
        exerciseId: parsed.exerciseId,
        weightLb: parsed.weightLb,
        repsCompleted: parsed.repsCompleted,
        volumeLb,
        newPr,
      });

      res.status(201).json({
        setLog,
        newPr,
        totalVolume: updatedSession.totalVolume,
        partnerRotation,
        partnerRotationSuperseded,
        partnerTurnHeld,
      });
    } catch (err) {
      next(err);
    }
  });

  router.post('/sessions/:id/complete', async (req, res, next) => {
    try {
      const include = {
        template: { select: { name: true } },
        setLogs: {
          where: { deletedAtMs: null },
          include: {
            exercise: { select: { name: true, muscleGroup: true, accessory: true } },
          },
          orderBy: { timestamp: 'asc' as const },
        },
      };
      // Only an unfinished session is marked finished. A Finish retried after a lost reply (or a second
      // browser's Finish) then does not post the finished workout to Home Assistant and Nostr a second time.
      // One conditional write also settles two Finishes that arrive together, so exactly one of them does the work,
      // and a sync deletion landing between a liveness check and the update can't complete a deleted workout (or
      // send its completion events).
      // Mark, then read, in one transaction: the workout posted is the row as it stands once marked, so a set
      // logged before the mark is in it (Prisma opens SQLite transactions with BEGIN IMMEDIATE, so a set written
      // meanwhile waits for the commit). A read that fails rolls the mark back, so a retry still posts the workout.
      const completedAt = new Date();
      const finished = await prisma.$transaction(async (tx) => {
        const marked = await tx.workoutSession.updateMany({
          where: { id: req.params.id, completedAt: null, ...LIVE_SESSION },
          data: { completedAt, pausedAt: null, pausedStepIndex: null, pausedExerciseId: null },
        });
        const completed = await tx.workoutSession.findFirst({ where: { id: req.params.id, ...LIVE_SESSION }, include });
        return completed ? { marked, completed } : null;
      });
      if (!finished) {
        // A workout a sync deleted may still be the active one here: stop advertising it (no
        // completion event), as a sync push does when it deletes the active workout.
        const deleted = await prisma.workoutSession.findFirst({
          where: { id: req.params.id, NOT: LIVE_SESSION },
          select: { id: true },
        });
        if (deleted) endDeletedActiveSession(deleted.id, bridge.disableResistance);
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      const { marked, completed } = finished;
      // The workout shown ends only if it is the one finished, whether this call marked it or it was already
      // marked (a kiosk sync can mark it without ending it here). Finishing an older, unfinished workout leaves
      // a workout started since active, with its rest timer.
      if (sessionCoordinator.getState().activeSessionId === req.params.id) {
        sessionCoordinator.setActiveSession(null, null);
        sessionCoordinator.setRestTimer(null);
      }
      if (sessionCoordinator.getState().pausedWorkout?.sessionId === req.params.id) {
        try {
          const nextPaused = await loadPausedWorkoutForUser(sessionCoordinator.getState().activeUserId || completed.userId);
          sessionCoordinator.setPausedWorkout(nextPaused);
        } catch (refreshErr) {
          console.warn('[Sessions] Failed to refresh paused workout summary after completion:', refreshErr);
        }
      }
      if (marked.count === 0) {
        res.json(completed);
        return;
      }
      void homeAssistantBus.publishSessionEvent('workout_completed', {
        userId: completed.userId,
        sessionId: completed.id,
        routineName: completed.template?.name ?? 'Free Lift',
        totalVolumeLb: completed.totalVolume,
        setsCount: loggedSetCount(completed.setLogs),
      });
      // The starter's shared workout counts only their own sets, not a work-in partner's
      // (a set with no recorded lifter is the starter's), matching the kiosk's Nostr share.
      const starterSets = completed.setLogs.filter((s) => s.userId == null || s.userId === completed.userId);
      void publishWorkout(completed.userId, {
        sessionId: completed.id,
        routineName: completed.template?.name ?? 'Free Lift',
        totalVolumeLb:
          starterSets.length === completed.setLogs.length
            ? completed.totalVolume
            : starterSets.reduce((sum, s) => sum + s.volumeLb, 0),
        durationSec: completed.startedAt
          ? Math.round((Date.now() - completed.startedAt.getTime()) / 1000)
          : 0,
        setLogs: starterSets,
      }).catch((err) => {
        console.warn('[Nostr] Auto-publish failed:', err);
      });
      res.json(completed);
    } catch (err) {
      next(err);
    }
  });

  // Pause / park an active workout ("Resume Later")
  router.post('/sessions/:id/pause', async (req, res, next) => {
    try {
      const schema = z.object({
        stepIndex: z.number().int().min(0).max(500).nullable().optional(),
        exerciseId: z.string().trim().max(120).nullable().optional(),
      });
      const parsed = schema.parse(req.body ?? {});
      const isActivePause = sessionCoordinator.getState().activeSessionId === req.params.id;
      if (isActivePause) {
        const refusal =
          bridge.getHardwareDisengageRefusal?.() ??
          (bridge.isDaemonConnected() ? { code: 'ENGAGED', reason: 'unknown' } : null);
        if (refusal) {
          res.status(409).json({
            error:
              refusal.reason === 'engaged'
                ? 'Turn weight off before pausing workout'
                : 'Waiting for trainer telemetry to confirm weight is off before pausing',
            code: refusal.code,
          });
          return;
        }
      }
      const pausedAt = new Date();
      const fallbackExerciseId = isActivePause
        ? sessionCoordinator.getState().activeExerciseId
        : null;
      const pauseResult = await prisma.$transaction(async (tx) => {
        const current = await tx.workoutSession.findFirst({
          where: { id: req.params.id, ...LIVE_SESSION },
          select: { id: true, userId: true, completedAt: true, pausedStepIndex: true, pausedExerciseId: true },
        });
        if (!current) return { status: 'not_found' as const };
        if (current.completedAt) return { status: 'completed' as const };
        const nextStepIndex = parsed.stepIndex !== undefined ? parsed.stepIndex : current.pausedStepIndex ?? null;
        const nextExerciseId =
          parsed.exerciseId !== undefined
            ? parsed.exerciseId
            : fallbackExerciseId ?? current.pausedExerciseId ?? null;
        const updatedCount = await tx.workoutSession.updateMany({
          where: { id: current.id, completedAt: null, ...LIVE_SESSION },
          data: {
            pausedAt,
            pausedStepIndex: nextStepIndex,
            pausedExerciseId: nextExerciseId,
          },
        });
        if (updatedCount.count === 0) {
          const latest = await tx.workoutSession.findFirst({
            where: { id: current.id, ...LIVE_SESSION },
            select: { completedAt: true },
          });
          return latest?.completedAt ? { status: 'completed' as const } : { status: 'not_found' as const };
        }
        const session = await tx.workoutSession.findUnique({
          where: { id: current.id },
          include: {
            template: { select: { name: true } },
            setLogs: {
              where: { deletedAtMs: null },
              include: {
                exercise: { select: { name: true, muscleGroup: true, accessory: true } },
              },
              orderBy: { timestamp: 'asc' as const },
            },
          },
        });
        if (!session) return { status: 'not_found' as const };
        return { status: 'paused' as const, session };
      });
      if (pauseResult.status === 'not_found') {
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      if (pauseResult.status === 'completed') {
        res.status(409).json({ error: 'Completed workout cannot be paused' });
        return;
      }
      const updated = pauseResult.session;
      if (isActivePause && sessionCoordinator.getState().activeSessionId === updated.id) {
        sessionCoordinator.setActiveSession(null, null);
        sessionCoordinator.setRestTimer(null);
      }
      const pausedWorkout = await loadPausedWorkoutForUser(updated.userId);
      const latestState = sessionCoordinator.getState();
      if (
        (!latestState.activeUserId || latestState.activeUserId === updated.userId) &&
        latestState.activeSessionId !== updated.id
      ) {
        sessionCoordinator.setPausedWorkout(pausedWorkout);
      }
      res.json({ session: updated, pausedWorkout });
    } catch (err) {
      next(err);
    }
  });

  // Resume a paused workout
  router.post('/sessions/:id/resume', async (req, res, next) => {
    try {
      const resumeResult = await prisma.$transaction(async (tx) => {
        const current = await tx.workoutSession.findFirst({
          where: { id: req.params.id, ...LIVE_SESSION },
          include: {
            template: true,
            setLogs: {
              where: { deletedAtMs: null },
              include: {
                exercise: { select: { name: true, muscleGroup: true, accessory: true } },
              },
              orderBy: { timestamp: 'asc' as const },
            },
          },
        });
        if (!current) return { status: 'not_found' as const };
        if (current.completedAt) return { status: 'completed' as const };
        const updatedCount = await tx.workoutSession.updateMany({
          where: { id: current.id, completedAt: null, ...LIVE_SESSION },
          data: {
            pausedAt: null,
            pausedStepIndex: null,
            pausedExerciseId: null,
          },
        });
        if (updatedCount.count === 0) {
          const latest = await tx.workoutSession.findFirst({
            where: { id: current.id, ...LIVE_SESSION },
            select: { completedAt: true },
          });
          return latest?.completedAt ? { status: 'completed' as const } : { status: 'not_found' as const };
        }
        const resumed = await tx.workoutSession.findUnique({
          where: { id: current.id },
          include: {
            template: { select: { name: true } },
            setLogs: {
              where: { deletedAtMs: null },
              include: {
                exercise: { select: { name: true, muscleGroup: true, accessory: true } },
              },
              orderBy: { timestamp: 'asc' as const },
            },
          },
        });
        if (!resumed) return { status: 'not_found' as const };
        const stepIndex = current.pausedStepIndex ?? null;
        const exerciseId = current.pausedExerciseId ?? current.setLogs[current.setLogs.length - 1]?.exerciseId ?? null;
        return { status: 'resumed' as const, resumed, stepIndex, exerciseId, template: current.template };
      });
      if (resumeResult.status === 'not_found') {
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      if (resumeResult.status === 'completed') {
        res.status(409).json({ error: 'Completed workout cannot be resumed' });
        return;
      }
      const { resumed, stepIndex, exerciseId, template } = resumeResult;
      sessionCoordinator.setActiveSession(resumed.id, exerciseId);
      sessionCoordinator.setRestTimer(null);
      if (sessionCoordinator.getState().pausedWorkout?.sessionId === resumed.id) {
        const nextPaused = await loadPausedWorkoutForUser(sessionCoordinator.getState().activeUserId || resumed.userId);
        sessionCoordinator.setPausedWorkout(nextPaused);
      }
      res.json({
        session: resumed,
        stepIndex,
        exerciseId,
        template: template
          ? {
              ...template,
              blocks: (() => {
                try {
                  const parsedBlocks = JSON.parse(template.blocksJson);
                  return Array.isArray(parsedBlocks) ? parsedBlocks : [];
                } catch {
                  return [];
                }
              })(),
              scheduleDays: parseScheduleDays(template.scheduleDays),
            }
          : null,
      });
    } catch (err) {
      next(err);
    }
  });

  // Discard an in-progress or paused workout without saving it to history
  router.post('/sessions/:id/discard', async (req, res, next) => {
    try {
      const discardResult = await prisma.$transaction(async (tx) => {
        const current = await tx.workoutSession.findFirst({
          where: { id: req.params.id, ...LIVE_SESSION },
          select: { id: true, userId: true, completedAt: true, revisionMs: true, startedAt: true },
        });
        if (!current) return { status: 'not_found' as const };
        if (current.completedAt) return { status: 'completed' as const };
        const nowMs = Math.max(Date.now(), Math.trunc(current.revisionMs ?? current.startedAt.getTime()) + 1);
        const updatedCount = await tx.workoutSession.updateMany({
          where: { id: current.id, completedAt: null, ...LIVE_SESSION },
          data: {
            deletedAtMs: nowMs,
            revisionMs: nowMs,
            pausedAt: null,
            pausedStepIndex: null,
            pausedExerciseId: null,
          },
        });
        if (updatedCount.count === 0) {
          const latest = await tx.workoutSession.findFirst({
            where: { id: current.id, ...LIVE_SESSION },
            select: { completedAt: true },
          });
          return latest?.completedAt ? { status: 'completed' as const } : { status: 'not_found' as const };
        }
        await tx.setLog.updateMany({
          where: { sessionId: current.id, deletedAtMs: null },
          data: { deletedAtMs: nowMs, revisionMs: nowMs },
        });
        return { status: 'discarded' as const, id: current.id, userId: current.userId };
      });
      if (discardResult.status === 'not_found') {
        res.status(404).json({ error: 'Workout session not found' });
        return;
      }
      if (discardResult.status === 'completed') {
        res.status(409).json({ error: 'Completed workout cannot be discarded' });
        return;
      }
      endDeletedActiveSession(discardResult.id, bridge.disableResistance);
      if (sessionCoordinator.getState().pausedWorkout?.sessionId === discardResult.id) {
        const nextPaused = await loadPausedWorkoutForUser(
          sessionCoordinator.getState().activeUserId || discardResult.userId
        );
        sessionCoordinator.setPausedWorkout(nextPaused);
      }
      res.json({ discarded: true, sessionId: discardResult.id });
    } catch (err) {
      next(err);
    }
  });

  router.get('/prs/:userId', async (req, res, next) => {
    try {
      // The stored record only goes up, so a deleted or lowered set would still drive the browser's
      // weight preset and PR cards: report the records from live sets (stored record only without counted sets).
      const prs = await liveRecords(prisma, req.params.userId);
      res.json(prs.map((pr) => ({ ...pr, exercise: toApiExerciseRow(pr.exercise) })));
    } catch (err) {
      next(err);
    }
  });

  // Home Assistant / MQTT Event Bus Diagnostics & Configuration
  router.get('/integrations/ha/status', (_req, res) => {
    res.json(homeAssistantBus.getStatus());
  });

  router.post('/integrations/ha/config', async (req, res, next) => {
    try {
      const schema = z.object({
        mqttBrokerUrl: z.string().max(300).optional(),
        mqttUsername: z.string().max(120).optional(),
        mqttPassword: z.string().max(200).optional(),
        mqttTopicPrefix: z.string().max(120).optional(),
        mqttDiscoveryEnabled: z.boolean().optional(),
        webhookUrl: z.string().max(400).optional(),
        webhookToken: z.string().max(300).optional(),
        haUrl: z.string().max(300).optional(),
        haToken: z.string().max(500).optional(),
      });
      const parsed = schema.parse(req.body ?? {});
      await homeAssistantBus.setConfig(parsed);
      res.json(homeAssistantBus.getStatus());
    } catch (err) {
      next(err);
    }
  });

  router.get('/integrations/ha/media-players', async (_req, res) => {
    try {
      const players = await homeAssistantBus.listMediaPlayers();
      res.json({ players });
    } catch (err) {
      res.status(502).json({
        players: [],
        error: err instanceof Error ? err.message : String(err),
      });
    }
  });

  router.post('/integrations/ha/test', async (req, res, next) => {
    try {
      const activeUserId = sessionCoordinator.getState().activeUserId;
      const user = await prisma.user.findUnique({ where: { id: activeUserId } });
      const record = await homeAssistantBus.publishSessionEvent('test_ping', {
        userId: activeUserId,
        userName: user?.name ?? 'Unknown',
        accentColor: user?.accentColor ?? '#00F0FF',
        note: typeof req.body?.note === 'string' ? req.body.note : 'Manual Home Assistant test trigger',
      });
      res.json({ status: 'published', event: record, bus: homeAssistantBus.getStatus() });
    } catch (err) {
      next(err);
    }
  });

  router.get('/readiness/:userId', async (req, res, next) => {
    try {
      res.set('Cache-Control', 'no-store');
      res.json(await loadMuscleReadiness(prisma, req.params.userId, Date.now()));
    } catch (err) {
      next(err);
    }
  });

  // Smart Progressive Overload Recommendation
  router.get('/overload/:userId/:exerciseId', async (req, res, next) => {
    try {
      const { userId, exerciseId } = req.params;
      const recentSets = await prisma.setLog.findMany({
        // The set's own lifter (partner mode); an older set without one belongs to its session's owner.
        where: {
          ...LIVE_SET,
          exerciseId,
          OR: [{ userId }, { userId: null, session: { userId } }],
        },
        orderBy: { timestamp: 'desc' },
        take: OVERLOAD_RECENT_SET_COUNT,
      });
      // From the lifter's live sets, so an edited or deleted set (History, sync) can't raise it.
      const prMaxLb = await workingMaxWeightLb(prisma, userId, exerciseId);
      res.json(computeOverloadSuggestion(recentSets, prMaxLb != null ? { maxWeightLb: prMaxLb } : null));
    } catch (err) {
      next(err);
    }
  });

  // Workout History Export (CSV & Apple Health / Strava-compatible JSON)
  router.get('/export/sessions.csv', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : sessionCoordinator.getState().activeUserId;
      const user = await prisma.user.findUnique({ where: { id: userId } });
      const unit: WeightUnit = user?.weightUnit === 'KG' ? 'KG' : 'LB';
      const sessions = await prisma.workoutSession.findMany({
        where: { userId, ...LIVE_SESSION },
        orderBy: { startedAt: 'desc' },
        include: {
          template: { select: { name: true } },
          setLogs: {
            where: { deletedAtMs: null },
            include: { exercise: { select: { name: true, muscleGroup: true, accessory: true } } },
            orderBy: { timestamp: 'asc' },
          },
        },
      });

      const escapeCsvCell = (value: string | number): string => {
        const str = String(value);
        const safe = /^[=+\-@\t\r]/.test(str) ? `'${str}` : str;
        return `"${safe.replace(/"/g, '""')}"`;
      };

      const header = ['SessionId', 'Routine', 'StartedAt', 'Exercise', 'MuscleGroup', 'Set', 'Mode', `Weight(${unit})`, 'Reps', `Volume(${unit})`, 'Timestamp', 'AssistedReps', `AssistedVolume(${unit})`, 'Side'];
      const rows = [header.join(',')];
      for (const s of sessions) {
        const routineName = s.template?.name ?? 'Free Lift';
        for (const log of s.setLogs) {
          rows.push([
            escapeCsvCell(s.id),
            escapeCsvCell(routineName),
            escapeCsvCell(s.startedAt.toISOString()),
            escapeCsvCell(log.exercise.name),
            escapeCsvCell(log.exercise.muscleGroup),
            String(log.setNumber),
            escapeCsvCell(log.mode),
            String(formatWeight(log.weightLb, unit)),
            String(log.repsCompleted),
            String(formatWeight(log.volumeLb, unit)),
            escapeCsvCell(log.timestamp.toISOString()),
            String(clampAssistedReps(log.assistedReps, log.repsCompleted) ?? ''),
            String(exportedAssistedVolume(log, unit, '')),
            String(log.side ?? ''),
          ].join(','));
        }
      }

      res.setHeader('Content-Type', 'text/csv; charset=utf-8');
      res.setHeader('Content-Disposition', `attachment; filename="swonal-workouts-${new Date().toISOString().slice(0, 10)}.csv"`);
      res.send(rows.join('\n'));
    } catch (err) {
      next(err);
    }
  });

  router.get('/export/sessions.json', async (req, res, next) => {
    try {
      const userId = typeof req.query.userId === 'string' ? req.query.userId : sessionCoordinator.getState().activeUserId;
      const user = await prisma.user.findUnique({ where: { id: userId } });
      const unit: WeightUnit = user?.weightUnit === 'KG' ? 'KG' : 'LB';
      const sessions = await prisma.workoutSession.findMany({
        where: { userId, ...LIVE_SESSION },
        orderBy: { startedAt: 'desc' },
        include: {
          template: { select: { name: true } },
          setLogs: {
            where: { deletedAtMs: null },
            include: { exercise: { select: { name: true, muscleGroup: true, accessory: true } } },
            orderBy: { timestamp: 'asc' },
          },
        },
      });

      res.setHeader('Content-Type', 'application/json; charset=utf-8');
      res.setHeader('Content-Disposition', `attachment; filename="swonal-workouts-${new Date().toISOString().slice(0, 10)}.json"`);
      res.json({
        exportedAt: new Date().toISOString(),
        source: 'swonal-ui',
        activityType: 'TraditionalStrengthTraining',
        athlete: user?.name ?? 'Athlete',
        unit,
        sessions: sessions.map((s) => ({
          id: s.id,
          routine: s.template?.name ?? 'Free Lift',
          startedAt: s.startedAt,
          completedAt: s.completedAt,
          totalVolume: formatWeight(s.totalVolume, unit),
          unit,
          sets: s.setLogs.map((l) => ({
            exercise: l.exercise.name,
            muscleGroup: l.exercise.muscleGroup,
            accessory: l.exercise.accessory,
            setNumber: l.setNumber,
            ...(l.side != null ? { side: l.side } : {}),
            mode: l.mode,
            weight: formatWeight(l.weightLb, unit),
            reps: l.repsCompleted,
            volume: formatWeight(l.volumeLb, unit),
            timestamp: l.timestamp,
            assistedReps: clampAssistedReps(l.assistedReps, l.repsCompleted),
            assistedVolume: exportedAssistedVolume(l, unit, null),
          })),
        })),
      });
    } catch (err) {
      next(err);
    }
  });

  // Experimental Tonal V1 Firmware ROM Modes opt-in
  router.get('/admin/experimental-modes', (_req, res) => {
    res.json({ enabled: getExperimentalModesEnabled() });
  });

  router.post('/admin/experimental-modes', async (req, res, next) => {
    try {
      const parsed = z.object({ enabled: z.boolean() }).parse(req.body);
      if (bridge.updateExperimentalModes) {
        const result = await bridge.updateExperimentalModes(parsed.enabled);
        if (!result.ok) {
          return res.status(502).json({
            ok: false,
            enabled: result.enabled,
            error: 'Motor daemon did not accept the experimental modes update',
          });
        }
        return res.json({ ok: true, enabled: result.enabled });
      }
      const enabled = setExperimentalModesEnabled(parsed.enabled);
      bridge.broadcastToClients({ type: 'experimental_modes_updated', enabled });
      res.json({ ok: true, enabled });
    } catch (err) {
      next(err);
    }
  });

  const adminBackupRestoreRateLimit = rateLimit({
    windowMs: 60_000,
    limit: 30,
    standardHeaders: true,
    legacyHeaders: false,
    message: { error: 'Too many backup/restore requests; please try again shortly.' },
  });

  // Download the optional catalog separately to retain the existing primary SQLite format.
  router.get('/admin/backup/program-library', adminBackupRestoreRateLimit, (_req, res, next) => {
    const tmpPath = path.join(os.tmpdir(), `swonal-program-library-${crypto.randomUUID()}.db`);
    const cleanup = () => { fs.promises.unlink(tmpPath).catch(() => {}); };
    try {
      if (!snapshotProgramLibrary(tmpPath)) return res.status(404).json({ error: 'No program library installed.' });
      return res.download(tmpPath, 'program-library.db', (error) => {
        cleanup();
        if (error && !res.headersSent) next(error);
      });
    } catch (error) {
      cleanup();
      return next(error);
    }
  });

  // SQLite Database Snapshot Backup (supports both /admin/backup and /admin/backup/db for APK parity)
  const handleBackupDb = async (_req: express.Request, res: Response, next: express.NextFunction) => {
    const tmpPath = path.join(os.tmpdir(), `swonal-backup-${crypto.randomUUID()}.db`);
    const cleanup = () => {
      fs.promises.unlink(tmpPath).catch(() => {});
    };
    try {
      await prisma.$executeRaw`VACUUM INTO ${tmpPath}`;
      res.setHeader('Content-Type', 'application/octet-stream');
      res.setHeader('Content-Disposition', `attachment; filename="swonal-backup-${new Date().toISOString().slice(0, 10)}.db"`);
      const stream = fs.createReadStream(tmpPath);
      res.on('close', cleanup);
      stream.on('error', (streamErr) => {
        cleanup();
        if (!res.headersSent) {
          next(streamErr);
        } else {
          res.destroy(streamErr);
        }
      });
      stream.pipe(res);
    } catch (err) {
      cleanup();
      next(err);
    }
  };
  router.get('/admin/backup', adminBackupRestoreRateLimit, handleBackupDb);
  router.get('/admin/backup/db', adminBackupRestoreRateLimit, handleBackupDb);

  // Portable JSON Restore Bundle Export & Import (parity with Android Kiosk /api/admin/restore/json)
  const RESTORE_BUNDLE_KEYS = [
    'version',
    'exportedAt',
    'users',
    'lifterProfiles',
    'programs',
    'programShelves',
    'programDeletions',
    'exercises',
    'templates',
    'sessions',
    'setLogs',
    'personalRecords',
    'friends',
  ];

  const MAX_JSON_RESTORE_BYTES = 10 * 1024 * 1024;
  const MAX_SQLITE_RESTORE_BYTES = 50 * 1024 * 1024;

  router.get('/admin/restore/json', adminBackupRestoreRateLimit, async (_req, res, next) => {
    try {
      const bundle = await buildRestoreBundle();
      const serialized = JSON.stringify(bundle);
      const sizeBytes = Buffer.byteLength(serialized, 'utf8');
      if (sizeBytes > MAX_JSON_RESTORE_BYTES) {
        return res.status(413).json({
          error:
            `JSON restore bundle is ${sizeBytes} bytes, which exceeds the 10 MiB (${MAX_JSON_RESTORE_BYTES} bytes) JSON restore limit. ` +
            'Use GET /api/admin/backup/db and POST /api/admin/restore/db instead (up to 50 MiB), or back up and restore /data/swonal.db directly if the SQLite database exceeds 50 MiB.',
          sizeBytes,
          maxBytes: MAX_JSON_RESTORE_BYTES,
          maxSqliteBytes: MAX_SQLITE_RESTORE_BYTES,
        });
      }
      res.setHeader('Content-Type', 'application/json; charset=utf-8');
      res.setHeader('Content-Disposition', 'attachment; filename="swonal-restore-bundle.json"');
      res.send(serialized);
    } catch (err) {
      next(err);
    }
  });

  router.post(
    '/admin/restore/json',
    adminBackupRestoreRateLimit,
    express.json({ limit: '10mb', type: ['application/json', 'application/*+json', 'text/plain'] }),
    async (req, res, next) => {
      try {
        const body = req.body;
        if (!body || typeof body !== 'object' || Array.isArray(body)) {
          return res.status(400).json({ error: 'Invalid JSON restore bundle: expected a JSON object' });
        }
        const record = body as Record<string, unknown>;
        const hasBundleKey = RESTORE_BUNDLE_KEYS.some((k) => k in record);
        if (!hasBundleKey) {
          return res.status(400).json({
            error:
              'Invalid JSON restore bundle: expected swonal-restore-bundle.json fields (users, exercises, templates, sessions, setLogs, personalRecords, friends)',
          });
        }

        const { acceptedCounts, rejectedTemplates, rejectedPrograms, conflictingPrograms } = await applySyncBundle(record, {
          mode: 'restore',
          broadcastToClients: bridge.broadcastToClients,
          notifyTonalSyncPoke: bridge.notifyTonalSyncPoke,
          disableResistance: bridge.disableResistance,
        });

        res.json({
          ok: true,
          restoredUsers: acceptedCounts.users,
          restoredExercises: acceptedCounts.exercises,
          restoredTemplates: acceptedCounts.templates,
          restoredSessions: acceptedCounts.sessions,
          restoredSetLogs: acceptedCounts.setLogs,
          restoredPersonalRecords: acceptedCounts.personalRecords,
          restoredFriends: acceptedCounts.friends,
          acceptedCounts,
          rejectedTemplates,
          rejectedPrograms,
          conflictingPrograms,
        });
      } catch (err) {
        next(err);
      }
    }
  );

  // SQLite Backup Import (supports both Android Kiosk snake_case swonal-backup.db and Prisma swonal.db)
  router.post(
    '/admin/restore/db',
    adminBackupRestoreRateLimit,
    express.raw({ limit: '50mb', type: '*/*' }),
    async (req, res, next) => {
      try {
        const buf = Buffer.isBuffer(req.body) ? req.body : Buffer.alloc(0);
        const { sourceSchema, bundle } = await extractRestoreBundleFromSqlite(buf);
        const { acceptedCounts, rejectedTemplates, rejectedPrograms, conflictingPrograms } = await applySyncBundle(bundle, {
          mode: 'restore',
          broadcastToClients: bridge.broadcastToClients,
          notifyTonalSyncPoke: bridge.notifyTonalSyncPoke,
          disableResistance: bridge.disableResistance,
        });

        res.json({
          ok: true,
          sourceSchema,
          restoredUsers: acceptedCounts.users,
          restoredExercises: acceptedCounts.exercises,
          restoredTemplates: acceptedCounts.templates,
          restoredSessions: acceptedCounts.sessions,
          restoredSetLogs: acceptedCounts.setLogs,
          restoredPersonalRecords: acceptedCounts.personalRecords,
          restoredFriends: acceptedCounts.friends,
          acceptedCounts,
          rejectedTemplates,
          rejectedPrograms,
          conflictingPrograms,
        });
      } catch (err) {
        next(err);
      }
    }
  );

  // BYOK AI Voice Coach
  router.get('/coach/config', (_req, res) => {
    res.json(aiCoachService.getPublicConfig());
  });

  router.post('/coach/config', (req, res, next) => {
    try {
      const schema = z.object({
        provider: z.enum(['local', 'openai', 'anthropic', 'gemini', 'ollama']).optional(),
        model: z.string().max(120).optional(),
        apiKey: z.string().max(300).optional(),
        baseUrl: z.string().max(300).optional(),
        clearApiKey: z.boolean().optional(),
      });
      const parsed = schema.parse(req.body);
      aiCoachService.setConfig(parsed);
      res.json(aiCoachService.getPublicConfig());
    } catch (err) {
      next(err);
    }
  });

  router.post('/coach/test', async (_req, res, next) => {
    try {
      const result = await aiCoachService.testConnection();
      res.json(result);
    } catch (err) {
      next(err);
    }
  });

  router.post('/coach/ask', async (req, res, next) => {
    try {
      const schema = z.object({
        userId: z.string().min(1).optional(),
        prompt: z.string().min(1).max(600),
        exerciseName: z.string().optional(),
        currentWeightLb: z.number().optional(),
        repCount: z.number().optional(),
        meanVelocity: z.number().optional(),
        velocityDropPct: z.number().optional(),
        // The active move is a Smart Bar move: spoken weights are bar totals (the action stays per arm).
        barTotal: z.boolean().optional(),
      });
      const parsed = schema.parse(req.body);
      const userId = parsed.userId ?? sessionCoordinator.getState().activeUserId;
      const result = await aiCoachService.ask({ ...parsed, userId });
      res.json(result);
    } catch (err) {
      next(err);
    }
  });

  // Network IP discovery for phone Companion QR code
  router.get('/network-info', (req, res) => {
    const ifaces = os.networkInterfaces();
    const candidates: Array<{ iface: string; address: string; score: number }> = [];

    const isVirtualOrCgnat = (ifaceName: string, addr: string): boolean => {
      const lower = ifaceName.toLowerCase();
      if (/^(docker|veth|br-|virbr|tun|tap|utun|tailscale|wg)/.test(lower)) return true;
      if (/^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(addr)) return true;
      if (/^172\.(1[6-9]|2\d|3[0-1])\./.test(addr)) return true;
      return false;
    };

    for (const [iface, entries] of Object.entries(ifaces)) {
      if (!entries) continue;
      for (const entry of entries) {
        if (entry.family !== 'IPv4' || entry.internal) continue;
        if (isVirtualOrCgnat(iface, entry.address)) continue;
        const lower = iface.toLowerCase();
        let score = 10;
        if (/^(wl|wlan|en|eth|enp)/.test(lower)) {
          score = 20;
        }
        if (entry.address.startsWith('192.168.') || entry.address.startsWith('10.')) {
          score += 5;
        }
        candidates.push({ iface, address: entry.address, score });
      }
    }

    candidates.sort((a, b) => b.score - a.score);
    const ips = Array.from(new Set(candidates.map((c) => c.address)));
    const primaryIp = ips[0] ?? null;

    const hostHeader = req.get('host') || '';
    const portMatch = hostHeader.match(/:(\d+)$/);
    const port = portMatch ? Number(portMatch[1]) : Number(process.env.PORT || 3000);
    const overrideBase = getEffectivePublicBaseUrl();
    const companionBaseUrl =
      overrideBase || (primaryIp ? `${req.protocol}://${primaryIp}:${port}` : null);

    const distSibling = path.resolve(__dirname, 'mcp/stdio.js');
    const mcpStdioPath = fs.existsSync(distSibling)
      ? distSibling
      : path.resolve(__dirname, '../../../dist/server/mcp/stdio.js');

    res.json({
      primaryIp,
      ips,
      port,
      publicUrl: overrideBase || null,
      publicUrlOverride: getPublicUrlOverride(),
      companionBaseUrl,
      mcpStdioPath,
    });
  });

  router.post('/network-info/public-url', (req, res, next) => {
    try {
      const schema = z.object({
        publicUrl: z.string().max(300).nullable().optional(),
      });
      const parsed = schema.parse(req.body ?? {});
      const saved = setPublicUrlOverride(parsed.publicUrl ?? null);
      res.json({
        publicUrl: getEffectivePublicBaseUrl() || null,
        publicUrlOverride: saved,
      });
    } catch (err) {
      next(err);
    }
  });

  return router;
}
