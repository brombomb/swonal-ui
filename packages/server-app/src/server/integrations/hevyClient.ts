import { PrismaClient } from '@prisma/client';
import { prisma as defaultPrisma } from '../db';
import {
  getRuntimeSettings,
  PersistedHevySyncSummary,
  updateRuntimeSettings,
} from '../services/runtimeSettings';
import { ensureHevyTables } from '../services/schemaUpgrade';
import { MAX_WEIGHT_LB, MIN_WEIGHT_LB } from '../utils/units';

export const HEVY_API_BASE_URL = 'https://api.hevyapp.com';
const KG_TO_LB = 1 / 0.45359237;
const ROUTINES_PAGE_SIZE = 10;
const WORKOUTS_PAGE_SIZE = 10;
const MAX_ROUTINE_PAGES = 20;
const DEFAULT_WORKOUT_PAGES = 5;

export class HevyValidationError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'HevyValidationError';
  }
}

export class HevyApiError extends Error {
  readonly statusCode?: number;
  constructor(message: string, statusCode?: number) {
    super(message);
    this.name = 'HevyApiError';
    this.statusCode = statusCode;
  }
}

function validateHevyApiKey(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) {
    throw new HevyValidationError('Hevy API key cannot be empty');
  }
  if (trimmed.length > 300) {
    throw new HevyValidationError('Hevy API key is too long');
  }
  for (let i = 0; i < trimmed.length; i++) {
    const code = trimmed.charCodeAt(i);
    if (code < 0x21 || code > 0x7e) {
      throw new HevyValidationError('Hevy API key must contain only visible ASCII characters');
    }
  }
  return trimmed;
}

function sanitizeHevyError(err: unknown, apiKey?: string): string {
  let msg = err instanceof Error ? err.message : String(err);
  if (apiKey) {
    msg = msg.split(apiKey).join('[REDACTED]');
  }
  return msg.replace(/[\r\n]+/g, ' ').slice(0, 240);
}

export type HevyWeightMode = 'per_arm' | 'total';

export interface HevySetPayload {
  index?: number;
  type?: string;
  weight_kg?: number | null;
  reps?: number | null;
  rep_range?: { start?: number | null; end?: number | null } | null;
  distance_meters?: number | null;
  duration_seconds?: number | null;
  rpe?: number | null;
  custom_metric?: number | null;
}

export interface HevyRoutineExercisePayload {
  index?: number;
  title?: string;
  notes?: string | null;
  pinned_notes?: Array<{ id?: string; content?: string; created_at?: string | null }>;
  exercise_template_id?: string;
  superset_id?: number | null;
  rest_seconds?: number | null;
  sets?: HevySetPayload[];
}

export interface HevyRoutinePayload {
  id: string;
  title?: string;
  folder_id?: string | number | null;
  updated_at?: string | null;
  created_at?: string | null;
  exercises?: HevyRoutineExercisePayload[];
}

export interface HevyWorkoutPayload {
  id: string;
  title?: string;
  routine_id?: string | null;
  start_time?: string | null;
  end_time?: string | null;
  updated_at?: string | null;
  created_at?: string | null;
  exercises?: Array<{
    index?: number;
    title?: string;
    exercise_template_id?: string;
    sets?: HevySetPayload[];
  }>;
}

export interface HevyExerciseHistoryEntryPayload {
  workout_id?: string;
  workout_title?: string | null;
  workout_start_time?: string | null;
  workout_end_time?: string | null;
  exercise_template_id?: string | null;
  weight_kg?: number | null;
  reps?: number | null;
  duration_seconds?: number | null;
  set_type?: string | null;
  type?: string | null;
}

export interface HevyExerciseTemplatePayload {
  id?: string;
  title?: string;
  type?: string | null;
  primary_muscle_group?: string | null;
  secondary_muscle_groups?: string[];
  equipment?: string | null;
  is_custom?: boolean;
}

export interface HevyExerciseMappingView {
  hevyTemplateId: string;
  hevyTitle: string;
  hevyEquipment: string | null;
  hevyType: string | null;
  isDurationOnly: boolean;
  swonalExerciseId: string | null;
  swonalExerciseName: string | null;
  swonalExercisePlace: string | null;
  isOffTonal: boolean;
  weightMode: HevyWeightMode;
  lastWeightKg: number | null;
  lastWeightLb: number | null;
  lastReps: number | null;
  lastWorkoutAt: string | null;
  autoMapped: boolean;
  updatedAtMs: number;
}

export interface HevyStatusView {
  configured: boolean;
  readOnly: true;
  apiBaseUrl: string;
  lastSyncedAt: string | null;
  lastError: string | null;
  lastSyncSummary: PersistedHevySyncSummary | null;
  mappingCount: number;
  syncedRoutineCount: number;
}

export function normalizeWeightMode(raw: string | null | undefined): HevyWeightMode {
  return raw?.trim().toLowerCase() === 'total' ? 'total' : 'per_arm';
}

export function isValidWeightMode(raw: string | null | undefined): raw is HevyWeightMode {
  const v = raw?.trim().toLowerCase();
  return v === 'per_arm' || v === 'total';
}

export function hevyKgToSwonalLb(
  weightKg: number | null | undefined,
  weightMode: string,
  isOffTonal: boolean
): number | null {
  if (weightKg == null || !Number.isFinite(weightKg) || weightKg <= 0) return null;
  const rawLb = weightKg * KG_TO_LB;
  const adjusted = normalizeWeightMode(weightMode) === 'total' ? rawLb / 2 : rawLb;
  const halfRounded = Math.round(adjusted * 2) / 2;
  const minLb = isOffTonal ? 0.5 : MIN_WEIGHT_LB;
  return Math.min(MAX_WEIGHT_LB, Math.max(minLb, halfRounded));
}

function normalizeExerciseName(raw: string): string {
  return raw
    .replace(/\([^)]*\)/g, ' ')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
}

function mapMuscleGroup(raw: string | null | undefined): string | null {
  switch (raw?.trim().toLowerCase()) {
    case 'chest':
      return 'Chest';
    case 'lats':
    case 'upper_back':
    case 'lower_back':
    case 'traps':
      return 'Back';
    case 'shoulders':
      return 'Shoulders';
    case 'biceps':
      return 'Biceps';
    case 'triceps':
      return 'Triceps';
    case 'forearms':
      return 'Forearms';
    case 'quadriceps':
    case 'hamstrings':
    case 'glutes':
    case 'calves':
    case 'adductors':
    case 'abductors':
      return 'Legs';
    case 'abdominals':
      return 'Core';
    case 'full_body':
    case 'cardio':
      return 'Full Body';
    default:
      return null;
  }
}

function inferMuscleGroupFromTitle(lower: string): string {
  if (/(bench|chest|decline press|pec)/.test(lower)) return 'Chest';
  if (/(pulldown|row|lat|pull up|chin up)/.test(lower)) return 'Back';
  if (/(shoulder|lateral raise|front raise|delt)/.test(lower)) return 'Shoulders';
  if (/(tricep|pushdown|skull)/.test(lower)) return 'Triceps';
  if (/(bicep|curl)/.test(lower)) return 'Biceps';
  if (/(squat|deadlift|lunge|calf|leg)/.test(lower)) return 'Legs';
  if (/(crunch|twist|plank|\bab\b)/.test(lower)) return 'Core';
  return 'Full Body';
}

function inferArmPositions(title: string): {
  recommendedHeight: number;
  recommendedRotation: number;
  recommendedAngle: number;
} {
  const lower = title.trim().toLowerCase();
  if (/(bench|incline press|chest fly)/.test(lower)) {
    return { recommendedHeight: 1, recommendedRotation: 4, recommendedAngle: 1 };
  }
  if (/(decline press|lat pulldown|pushdown|straight arm)/.test(lower)) {
    return { recommendedHeight: 9, recommendedRotation: 2, recommendedAngle: 1 };
  }
  if (/(overhead tricep|tricep extension)/.test(lower)) {
    return { recommendedHeight: 6, recommendedRotation: 2, recommendedAngle: 1 };
  }
  if (/(curl|squat|deadlift|calf|lateral raise|front raise|shoulder press|overhead press)/.test(lower)) {
    return { recommendedHeight: 1, recommendedRotation: 2, recommendedAngle: 1 };
  }
  return { recommendedHeight: 4, recommendedRotation: 2, recommendedAngle: 1 };
}

function normalizeSelectableAccessory(raw: string | null | undefined): 'HANDLES' | 'BAR' | 'ROPE' | null {
  const v = raw?.trim().toUpperCase();
  if (v === 'HANDLES' || v === 'BAR' || v === 'ROPE') return v;
  return null;
}

export function inferHevyExerciseDefaults(args: {
  title: string;
  equipment?: string | null;
  hevyType?: string | null;
  primaryMuscleGroup?: string | null;
  secondaryMuscleGroups?: string[];
  hasWeights: boolean;
  hasDurationOnly: boolean;
}): {
  isOffTonal: boolean;
  weightMode: HevyWeightMode;
  accessory: string;
  muscleGroup: string;
  muscleGroups: string[];
  sides: 'together' | 'one-side';
  tracking: 'reps' | 'time';
} {
  const lower = args.title.trim().toLowerCase();
  const eq = (args.equipment ?? '').trim().toLowerCase();
  const type = (args.hevyType ?? '').trim().toLowerCase();

  const isSingleSide =
    /(single[- ]arm|one[- ]arm|unilateral|bulgarian split|single[- ]leg)/.test(lower);
  const isDumbbell =
    eq === 'dumbbell' ||
    eq === 'kettlebell' ||
    /(dumbbell|goblet|pinwheel|cross body hammer|kettlebell)/.test(lower);
  const isBodyweightOrMobility =
    type === 'duration' ||
    type === 'reps_only' ||
    args.hasDurationOnly ||
    /(stretch|reverse crunch|inverted row)/.test(lower) ||
    ((eq === 'none' || eq === 'other') && !args.hasWeights);
  const isWeightedOffTonalFloor =
    !isBodyweightOrMobility &&
    (type === 'bodyweight_weighted' || /(russian twist|crunch \(weighted\))/.test(lower));

  const isOffTonal = isDumbbell || isBodyweightOrMobility || isWeightedOffTonalFloor;

  const accessory = isBodyweightOrMobility
    ? 'BODYWEIGHT'
    : isOffTonal
      ? 'HANDLES'
      : eq === 'barbell' || /(barbell|straight bar|lat pulldown)/.test(lower)
        ? 'BAR'
        : /(rope|overhead triceps|tricep extension)/.test(lower)
          ? 'ROPE'
          : 'HANDLES';

  const weightMode: HevyWeightMode = isSingleSide
    ? 'per_arm'
    : isOffTonal
      ? 'per_arm'
      : accessory === 'BAR'
        ? 'total'
        : lower.includes('cable') &&
            !lower.includes('rope') &&
            /(press|pulldown|row|fly)/.test(lower)
          ? 'total'
          : 'per_arm';

  const primary = mapMuscleGroup(args.primaryMuscleGroup) ?? inferMuscleGroupFromTitle(lower);
  const allGroups = Array.from(
    new Set([primary, ...(args.secondaryMuscleGroups ?? []).map(mapMuscleGroup).filter((g): g is string => Boolean(g))])
  );

  return {
    isOffTonal,
    weightMode,
    accessory,
    muscleGroup: primary,
    muscleGroups: allGroups,
    sides: isSingleSide ? 'one-side' : 'together',
    tracking: args.hasDurationOnly || type === 'duration' ? 'time' : 'reps',
  };
}

function pickWorkingSet(sets: HevySetPayload[] | undefined): HevySetPayload | null {
  const weighted = (sets ?? []).filter((s) => typeof s.weight_kg === 'number' && s.weight_kg > 0);
  if (weighted.length === 0) return null;
  const nonWarmup = weighted.filter((s) => (s.type ?? 'normal').toLowerCase() !== 'warmup');
  const pool = nonWarmup.length > 0 ? nonWarmup : weighted;
  return pool.reduce((best, cur) => ((cur.index ?? 0) >= (best.index ?? 0) ? cur : best), pool[0]);
}

function pickDefaultReps(sets: HevySetPayload[] | undefined): number | null {
  for (const s of sets ?? []) {
    if (typeof s.reps === 'number' && s.reps > 0) return Math.round(s.reps);
    if (typeof s.rep_range?.start === 'number' && s.rep_range.start > 0) return Math.round(s.rep_range.start);
    if (typeof s.rep_range?.end === 'number' && s.rep_range.end > 0) return Math.round(s.rep_range.end);
  }
  return null;
}

function parseIsoMs(iso: string | null | undefined): number {
  if (!iso) return 0;
  const parsed = Date.parse(iso);
  return Number.isFinite(parsed) ? parsed : 0;
}

function buildExerciseNote(ex: HevyRoutineExercisePayload): string | undefined {
  const parts: string[] = [];
  if (ex.notes?.trim()) parts.push(ex.notes.trim());
  for (const p of ex.pinned_notes ?? []) {
    const c = p.content?.trim();
    if (c && !parts.some((existing) => existing.toLowerCase() === c.toLowerCase())) {
      parts.push(c);
    }
  }
  const joined = parts.join(' • ').slice(0, 240);
  return joined || undefined;
}

export type HevyFetchFn = (url: string, init: RequestInit) => Promise<globalThis.Response>;

interface MappingRow {
  hevyTemplateId: string;
  hevyTitle: string;
  hevyEquipment: string | null;
  hevyType: string | null;
  isDurationOnly: number | boolean;
  swonalExerciseId: string | null;
  swonalExerciseName: string | null;
  swonalExercisePlace: string | null;
  isOffTonal: number | boolean;
  weightMode: string;
  lastWeightKg: number | null;
  lastWeightLb: number | null;
  lastReps: number | null;
  lastWorkoutAt: string | null;
  autoMapped: number | boolean;
  updatedAtMs: number;
}

interface RoutineLinkRow {
  hevyRoutineId: string;
  userId: string;
  swonalTemplateId: string;
  hevyTitle: string;
  hevyUpdatedAt: string | null;
  lastSyncedAt: string;
  itemHevyIdsJson: string | null;
}

function reconcileAllowedSetJson(existingJson: string | null | undefined, recommended: number): string | undefined {
  if (!existingJson) return undefined;
  try {
    const parsed = JSON.parse(existingJson);
    if (!Array.isArray(parsed)) return '[]';
    const nums = parsed.filter((v): v is number => typeof v === 'number' && Number.isInteger(v));
    if (nums.length === 0) return undefined;
    if (nums.includes(recommended)) return undefined;
    const merged = Array.from(new Set([...nums, recommended])).sort((a, b) => a - b);
    return JSON.stringify(merged);
  } catch {
    return '[]';
  }
}

function reconcileAllowedPositionsForArms(
  existing: { allowedHeights?: string | null; allowedRotations?: string | null; allowedAngles?: string | null },
  arms: { recommendedHeight: number; recommendedRotation: number; recommendedAngle: number }
): { allowedHeights?: string; allowedRotations?: string; allowedAngles?: string } {
  const out: { allowedHeights?: string; allowedRotations?: string; allowedAngles?: string } = {};
  const h = reconcileAllowedSetJson(existing.allowedHeights, arms.recommendedHeight);
  const r = reconcileAllowedSetJson(existing.allowedRotations, arms.recommendedRotation);
  const a = reconcileAllowedSetJson(existing.allowedAngles, arms.recommendedAngle);
  if (h !== undefined) out.allowedHeights = h;
  if (r !== undefined) out.allowedRotations = r;
  if (a !== undefined) out.allowedAngles = a;
  return out;
}

export class HevyReadService {
  private readonly prisma: PrismaClient;
  private readonly baseUrl: string;
  private readonly fetchFn: HevyFetchFn;
  private configVersion = 0;
  private syncLock: Promise<unknown> = Promise.resolve();
  private stateLock: Promise<unknown> = Promise.resolve();

  constructor(opts?: { prisma?: PrismaClient; baseUrl?: string; fetchFn?: HevyFetchFn }) {
    this.prisma = opts?.prisma ?? defaultPrisma;
    this.baseUrl = (opts?.baseUrl ?? HEVY_API_BASE_URL).replace(/\/+$/, '');
    this.fetchFn = opts?.fetchFn ?? ((url, init) => fetch(url, init));
  }

  private withSyncLock<T>(fn: () => Promise<T>): Promise<T> {
    const next = this.syncLock.then(fn, fn);
    this.syncLock = next.catch(() => {});
    return next;
  }

  private withStateLock<T>(fn: () => Promise<T>): Promise<T> {
    const next = this.stateLock.then(fn, fn);
    this.stateLock = next.catch(() => {});
    return next;
  }

  private async getAllExerciseNamesLower(): Promise<Set<string>> {
    // Include soft-deleted exercises because Exercise.name has a unique index across all rows.
    const rows = await this.prisma.exercise.findMany({ select: { name: true } });
    return new Set(rows.map((e) => e.name.trim().toLowerCase()));
  }

  private async ensureTables(): Promise<void> {
    await ensureHevyTables(this.prisma, () => {});
  }

  async getStatus(): Promise<HevyStatusView> {
    await this.ensureTables();
    const cfg = getRuntimeSettings().hevy ?? {};
    const [mappingCountRow, routineCountRow] = await Promise.all([
      this.prisma.$queryRawUnsafe<Array<{ c: number | bigint }>>(
        `SELECT COUNT(*) AS c FROM "HevyExerciseMapping"`
      ),
      this.prisma.$queryRawUnsafe<Array<{ c: number | bigint }>>(
        `SELECT COUNT(*) AS c FROM "HevyRoutineLink" l JOIN "WorkoutTemplate" t ON t."id" = l."swonalTemplateId" AND t."deletedAt" IS NULL`
      ),
    ]);
    return {
      configured: Boolean(cfg.apiKey?.trim()),
      readOnly: true,
      apiBaseUrl: this.baseUrl,
      lastSyncedAt: cfg.lastSyncedAt ?? null,
      lastError: cfg.lastError ?? null,
      lastSyncSummary: cfg.lastSyncSummary ?? null,
      mappingCount: Number(mappingCountRow[0]?.c ?? 0),
      syncedRoutineCount: Number(routineCountRow[0]?.c ?? 0),
    };
  }

  async updateConfig(patch: { apiKey?: string; clearApiKey?: boolean }): Promise<HevyStatusView> {
    const validatedKey =
      patch.clearApiKey || patch.apiKey === undefined
        ? undefined
        : patch.apiKey.trim() === ''
          ? ''
          : validateHevyApiKey(patch.apiKey);
    await this.withStateLock(async () => {
      const cur = getRuntimeSettings().hevy ?? {};
      const nextApiKey = patch.clearApiKey
        ? undefined
        : patch.apiKey !== undefined
          ? validatedKey || undefined
          : cur.apiKey;
      updateRuntimeSettings({
        hevy: {
          ...cur,
          apiKey: nextApiKey,
          lastError: patch.clearApiKey || Boolean(validatedKey) ? null : cur.lastError,
        },
      });
      this.configVersion++;
    });
    return this.getStatus();
  }

  async listMappings(): Promise<HevyExerciseMappingView[]> {
    await this.ensureTables();
    const rows = await this.prisma.$queryRawUnsafe<MappingRow[]>(`
      SELECT m."hevyTemplateId", m."hevyTitle", m."hevyEquipment", m."hevyType", m."isDurationOnly",
             m."swonalExerciseId", e."name" AS "swonalExerciseName", e."place" AS "swonalExercisePlace",
             m."isOffTonal", m."weightMode", m."lastWeightKg", m."lastWeightLb",
             m."lastReps", m."lastWorkoutAt", m."autoMapped", m."updatedAtMs"
      FROM "HevyExerciseMapping" m
      LEFT JOIN "Exercise" e ON e."id" = m."swonalExerciseId" AND e."deletedAt" IS NULL
      ORDER BY m."hevyTitle" COLLATE NOCASE ASC
    `);
    return rows.map((r) => this.toMappingView(r));
  }

  async getMapping(hevyTemplateId: string): Promise<HevyExerciseMappingView | null> {
    await this.ensureTables();
    const rows = await this.prisma.$queryRawUnsafe<MappingRow[]>(
      `
      SELECT m."hevyTemplateId", m."hevyTitle", m."hevyEquipment", m."hevyType", m."isDurationOnly",
             m."swonalExerciseId", e."name" AS "swonalExerciseName", e."place" AS "swonalExercisePlace",
             m."isOffTonal", m."weightMode", m."lastWeightKg", m."lastWeightLb",
             m."lastReps", m."lastWorkoutAt", m."autoMapped", m."updatedAtMs"
      FROM "HevyExerciseMapping" m
      LEFT JOIN "Exercise" e ON e."id" = m."swonalExerciseId" AND e."deletedAt" IS NULL
      WHERE m."hevyTemplateId" = ?
      `,
      hevyTemplateId
    );
    return rows[0] ? this.toMappingView(rows[0]) : null;
  }

  private toMappingView(r: MappingRow): HevyExerciseMappingView {
    return {
      hevyTemplateId: r.hevyTemplateId,
      hevyTitle: r.hevyTitle,
      hevyEquipment: r.hevyEquipment ?? null,
      hevyType: r.hevyType ?? null,
      isDurationOnly: Boolean(r.isDurationOnly),
      swonalExerciseId: r.swonalExerciseId ?? null,
      swonalExerciseName: r.swonalExerciseName ?? null,
      swonalExercisePlace: r.swonalExercisePlace ?? null,
      isOffTonal: Boolean(r.isOffTonal),
      weightMode: normalizeWeightMode(r.weightMode),
      lastWeightKg: r.lastWeightKg != null ? Number(r.lastWeightKg) : null,
      lastWeightLb: r.lastWeightLb != null ? Number(r.lastWeightLb) : null,
      lastReps: r.lastReps != null ? Number(r.lastReps) : null,
      lastWorkoutAt: r.lastWorkoutAt ?? null,
      autoMapped: Boolean(r.autoMapped),
      updatedAtMs: Number(r.updatedAtMs ?? 0),
    };
  }

  private async upsertMapping(m: {
    hevyTemplateId: string;
    hevyTitle: string;
    hevyEquipment: string | null;
    hevyType?: string | null;
    isDurationOnly?: boolean;
    swonalExerciseId: string | null;
    isOffTonal: boolean;
    weightMode: HevyWeightMode;
    lastWeightKg: number | null;
    lastWeightLb: number | null;
    lastReps: number | null;
    lastWorkoutAt: string | null;
    autoMapped: boolean;
  }): Promise<HevyExerciseMappingView> {
    const nowMs = Date.now();
    await this.prisma.$executeRawUnsafe(
      `
      INSERT INTO "HevyExerciseMapping" (
        "hevyTemplateId", "hevyTitle", "hevyEquipment", "hevyType", "isDurationOnly",
        "swonalExerciseId", "isOffTonal", "weightMode", "lastWeightKg", "lastWeightLb",
        "lastReps", "lastWorkoutAt", "autoMapped", "updatedAtMs"
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT("hevyTemplateId") DO UPDATE SET
        "hevyTitle" = excluded."hevyTitle",
        "hevyEquipment" = COALESCE(excluded."hevyEquipment", "HevyExerciseMapping"."hevyEquipment"),
        "hevyType" = COALESCE(excluded."hevyType", "HevyExerciseMapping"."hevyType"),
        "isDurationOnly" = excluded."isDurationOnly",
        "swonalExerciseId" = excluded."swonalExerciseId",
        "isOffTonal" = excluded."isOffTonal",
        "weightMode" = excluded."weightMode",
        "lastWeightKg" = excluded."lastWeightKg",
        "lastWeightLb" = excluded."lastWeightLb",
        "lastReps" = excluded."lastReps",
        "lastWorkoutAt" = excluded."lastWorkoutAt",
        "autoMapped" = excluded."autoMapped",
        "updatedAtMs" = excluded."updatedAtMs"
      `,
      m.hevyTemplateId,
      m.hevyTitle,
      m.hevyEquipment,
      m.hevyType ?? null,
      m.isDurationOnly ? 1 : 0,
      m.swonalExerciseId,
      m.isOffTonal ? 1 : 0,
      m.weightMode,
      m.lastWeightKg,
      m.lastWeightLb,
      m.lastReps,
      m.lastWorkoutAt,
      m.autoMapped ? 1 : 0,
      nowMs
    );
    return (await this.getMapping(m.hevyTemplateId))!;
  }

  async updateMapping(
    hevyTemplateId: string,
    patch: {
      swonalExerciseId?: string | null;
      isOffTonal?: boolean;
      weightMode?: string;
      tonalAccessory?: string;
    }
  ): Promise<HevyExerciseMappingView> {
    return this.withStateLock(async () => {
      await this.ensureTables();
      const existing = await this.getMapping(hevyTemplateId);
      if (!existing) {
        throw new HevyValidationError(`Hevy exercise mapping not found: ${hevyTemplateId}`);
      }
      if (patch.weightMode !== undefined && !isValidWeightMode(patch.weightMode)) {
        throw new HevyValidationError("weightMode must be 'per_arm' or 'total'");
      }
      const cleanAccessory =
        patch.tonalAccessory !== undefined ? normalizeSelectableAccessory(patch.tonalAccessory) : null;
      if (patch.tonalAccessory !== undefined && !cleanAccessory) {
        throw new HevyValidationError('tonalAccessory must be HANDLES, BAR, or ROPE');
      }

      const nextOffTonal = cleanAccessory ? false : (patch.isOffTonal ?? existing.isOffTonal);
      const nextWeightMode: HevyWeightMode =
        patch.weightMode !== undefined ? normalizeWeightMode(patch.weightMode) : existing.weightMode;
      let nextSwonalId = existing.swonalExerciseId;
      if (patch.swonalExerciseId !== undefined) {
        const cleaned = patch.swonalExerciseId?.trim() || null;
        if (cleaned) {
          const found = await this.prisma.exercise.findFirst({
            where: { id: cleaned, deletedAt: null },
          });
          if (!found) throw new HevyValidationError(`Swonal exercise not found: ${cleaned}`);
        }
        nextSwonalId = cleaned;
      }

      if (cleanAccessory && patch.swonalExerciseId === undefined) {
        const linked = nextSwonalId
          ? await this.prisma.exercise.findFirst({ where: { id: nextSwonalId, deletedAt: null } })
          : null;
        const inferred = inferHevyExerciseDefaults({
          title: existing.hevyTitle,
          equipment: existing.hevyEquipment,
          hasWeights: (existing.lastWeightKg ?? 0) > 0,
          hasDurationOnly: false,
        });
        const arms = inferArmPositions(existing.hevyTitle);
        let targetEx = linked;
        if (linked && !linked.catalogKey) {
          const isDefaultArms =
            linked.recommendedHeight === 4 &&
            linked.recommendedRotation === 2 &&
            linked.recommendedAngle === 1;
          targetEx = await this.prisma.exercise.update({
            where: { id: linked.id },
            data: {
              place: 'tonal',
              accessory: cleanAccessory,
              ...(isDefaultArms ? { ...arms, ...reconcileAllowedPositionsForArms(linked, arms) } : {}),
            },
          });
        } else {
          const allExercises = await this.prisma.exercise.findMany({ where: { deletedAt: null } });
          const existingCustom = allExercises.find(
            (e) => !e.catalogKey && (e.notes ?? '').includes(`(${existing.hevyTemplateId})`)
          );
          if (existingCustom) {
            targetEx = await this.prisma.exercise.update({
              where: { id: existingCustom.id },
              data: { place: 'tonal', accessory: cleanAccessory },
            });
          } else {
            const existingNames = await this.getAllExerciseNamesLower();
            const label = cleanAccessory[0] + cleanAccessory.slice(1).toLowerCase();
            const base = `${existing.hevyTitle.trim() || existing.hevyTemplateId} (${label})`;
            let name = base;
            let n = 2;
            while (existingNames.has(name.toLowerCase())) {
              name = `${base} ${n++}`;
            }
            targetEx = await this.prisma.exercise.create({
              data: {
                name,
                muscleGroup: inferred.muscleGroup,
                muscleGroups: JSON.stringify(inferred.muscleGroups),
                accessory: cleanAccessory,
                ...arms,
                unilateral: inferred.sides !== 'together',
                sides: inferred.sides,
                place: 'tonal',
                tracking: inferred.tracking,
                notes: `Imported from Hevy (${existing.hevyTemplateId})`,
              },
            });
          }
        }
        if (targetEx) {
          nextSwonalId = targetEx.id;
        }
      } else if (patch.isOffTonal !== undefined) {
        const linked = nextSwonalId
          ? await this.prisma.exercise.findFirst({ where: { id: nextSwonalId, deletedAt: null } })
          : null;
        const desiredPlace = nextOffTonal ? 'off-tonal' : 'tonal';
        if (linked && !linked.catalogKey) {
          if (linked.place !== desiredPlace) {
            await this.prisma.exercise.update({
              where: { id: linked.id },
              data: { place: desiredPlace },
            });
          }
        } else if (
          nextOffTonal &&
          patch.swonalExerciseId === undefined &&
          (!linked || (linked.place ?? 'tonal').toLowerCase() !== 'off-tonal')
        ) {
          const allExercises = await this.prisma.exercise.findMany({ where: { deletedAt: null } });
          const inferred = inferHevyExerciseDefaults({
            title: existing.hevyTitle,
            equipment: existing.hevyEquipment,
            hasWeights: (existing.lastWeightKg ?? 0) > 0,
            hasDurationOnly: false,
          });
          const normHevy = normalizeExerciseName(existing.hevyTitle);
          const existingOffTonal =
            allExercises.find(
              (e) =>
                (e.place ?? 'tonal').toLowerCase() === 'off-tonal' &&
                (e.name.trim().toLowerCase() === existing.hevyTitle.trim().toLowerCase() ||
                  normalizeExerciseName(e.name) === normHevy ||
                  (e.notes ?? '').includes(`(${existing.hevyTemplateId})`))
            ) ?? null;
          if (existingOffTonal) {
            nextSwonalId = existingOffTonal.id;
          } else {
            const existingNames = await this.getAllExerciseNamesLower();
            let name = existing.hevyTitle.trim() || `Hevy Exercise ${existing.hevyTemplateId}`;
            if (existingNames.has(name.toLowerCase())) {
              name = `${name} (Off-Tonal)`;
              let n = 2;
              while (existingNames.has(name.toLowerCase())) {
                name = `${existing.hevyTitle.trim()} (Off-Tonal) ${n++}`;
              }
            }
            const created = await this.prisma.exercise.create({
              data: {
                name,
                muscleGroup: inferred.muscleGroup,
                muscleGroups: JSON.stringify(inferred.muscleGroups),
                accessory: (existing.lastWeightKg ?? 0) > 0 ? 'HANDLES' : 'BODYWEIGHT',
                unilateral: inferred.sides !== 'together',
                sides: inferred.sides,
                place: 'off-tonal',
                tracking: inferred.tracking,
                notes: `Imported from Hevy (${existing.hevyTemplateId})`,
              },
            });
            nextSwonalId = created.id;
          }
        }
      }

      const recomputedLb = hevyKgToSwonalLb(existing.lastWeightKg, nextWeightMode, nextOffTonal);
      const saved = await this.upsertMapping({
        hevyTemplateId: existing.hevyTemplateId,
        hevyTitle: existing.hevyTitle,
        hevyEquipment: existing.hevyEquipment,
        hevyType: existing.hevyType,
        isDurationOnly: existing.isDurationOnly,
        swonalExerciseId: nextSwonalId,
        isOffTonal: nextOffTonal,
        weightMode: nextWeightMode,
        lastWeightKg: existing.lastWeightKg,
        lastWeightLb: recomputedLb,
        lastReps: existing.lastReps,
        lastWorkoutAt: existing.lastWorkoutAt,
        autoMapped: false,
      });

      await this.propagateMappingToSyncedTemplates(existing.swonalExerciseId, saved);
      return saved;
    });
  }

  /**
   * Resets a manually overridden Hevy mapping back to locally auto-inferred defaults (`autoMapped = true`)
   * without any outbound network call, recalculates `lastWeightLb`, and updates synced templates.
   */
  async resetMappingToAuto(hevyTemplateId: string): Promise<HevyExerciseMappingView> {
    return this.withStateLock(async () => {
      await this.ensureTables();
      const existing = await this.getMapping(hevyTemplateId);
      if (!existing) {
        throw new HevyValidationError(`Hevy exercise mapping not found: ${hevyTemplateId}`);
      }
      const allExercises = await this.prisma.exercise.findMany({ where: { deletedAt: null } });
      const hasWeights = (existing.lastWeightKg ?? 0) > 0;
      const inferred = inferHevyExerciseDefaults({
        title: existing.hevyTitle,
        equipment: existing.hevyEquipment,
        hevyType: existing.hevyType,
        hasWeights,
        hasDurationOnly: existing.isDurationOnly,
      });
      const desiredPlace = inferred.isOffTonal ? 'off-tonal' : 'tonal';
      const samePlace = allExercises.filter(
        (e) => (e.place ?? 'tonal').toLowerCase() === desiredPlace
      );
      const title = existing.hevyTitle.trim() || existing.hevyTemplateId;
      const normTitle = normalizeExerciseName(title);
      const exactMatch = samePlace.find((e) => e.name.trim().toLowerCase() === title.toLowerCase());
      const normMatches = normTitle
        ? samePlace.filter((e) => normalizeExerciseName(e.name) === normTitle)
        : [];
      const arms = inferArmPositions(title);
      let matched =
        exactMatch ??
        normMatches.find((e) => e.accessory.toUpperCase() === inferred.accessory) ??
        (!inferred.isOffTonal && inferred.accessory === 'BAR' && normTitle
          ? samePlace.find((e) => normalizeExerciseName(e.name) === `barbell ${normTitle}`) ?? null
          : null) ??
        normMatches[0] ??
        allExercises.find(
          (e) =>
            !e.catalogKey &&
            (e.notes ?? '').includes(`(${existing.hevyTemplateId})`) &&
            (e.place ?? 'tonal').toLowerCase() === desiredPlace
        ) ??
        allExercises.find(
          (e) => !e.catalogKey && (e.notes ?? '').includes(`(${existing.hevyTemplateId})`)
        ) ??
        null;

      if (matched && !matched.catalogKey && (matched.notes ?? '').includes(`(${existing.hevyTemplateId})`)) {
        // Restore inferred attachment, arm positions, and place on import-owned custom exercises,
        // reconciling any user-defined allowed position sets so recommended* never falls outside them.
        matched = await this.prisma.exercise.update({
          where: { id: matched.id },
          data: {
            place: desiredPlace,
            accessory: inferred.accessory,
            ...arms,
            ...reconcileAllowedPositionsForArms(matched, arms),
          },
        });
      } else if (!matched) {
        const existingNames = await this.getAllExerciseNamesLower();
        let name = title;
        if (existingNames.has(name.toLowerCase())) {
          const suffix = inferred.isOffTonal ? ' (Off-Tonal)' : ' (Hevy)';
          name = `${title}${suffix}`;
          let n = 2;
          while (existingNames.has(name.toLowerCase())) {
            name = `${title}${suffix} ${n++}`;
          }
        }
        matched = await this.prisma.exercise.create({
          data: {
            name,
            muscleGroup: inferred.muscleGroup,
            muscleGroups: JSON.stringify(inferred.muscleGroups),
            accessory: inferred.accessory,
            ...arms,
            unilateral: inferred.sides !== 'together',
            sides: inferred.sides,
            place: desiredPlace,
            tracking: inferred.tracking,
            notes: `Imported from Hevy (${existing.hevyTemplateId})`,
          },
        });
      }

      const recomputedLb = hevyKgToSwonalLb(
        existing.lastWeightKg,
        inferred.weightMode,
        inferred.isOffTonal
      );
      const saved = await this.upsertMapping({
        hevyTemplateId: existing.hevyTemplateId,
        hevyTitle: existing.hevyTitle,
        hevyEquipment: existing.hevyEquipment,
        hevyType: existing.hevyType,
        isDurationOnly: existing.isDurationOnly,
        swonalExerciseId: matched.id,
        isOffTonal: inferred.isOffTonal,
        weightMode: inferred.weightMode,
        lastWeightKg: existing.lastWeightKg,
        lastWeightLb: recomputedLb,
        lastReps: existing.lastReps,
        lastWorkoutAt: existing.lastWorkoutAt,
        autoMapped: true,
      });
      await this.propagateMappingToSyncedTemplates(existing.swonalExerciseId, saved);
      return saved;
    });
  }

  /**
   * Strictly read-only "Sync from Hevy" (HTTP GET only):
   * - GET /v1/routines
   * - GET /v1/workouts
   * - GET /v1/exercise_history/{exerciseTemplateId} (fallback for exercises outside recent workouts)
   * - Optional GET /v1/exercise_templates/{exerciseTemplateId} (for new unmapped templates)
   */
  async syncFromHevy(
    userId: string,
    opts?: { maxWorkoutPages?: number }
  ): Promise<PersistedHevySyncSummary> {
    return this.withSyncLock(async () => {
      await this.ensureTables();
      const { apiKey, startConfigVersion } = await this.withStateLock(async () => {
        const cur = getRuntimeSettings().hevy ?? {};
        const key = cur.apiKey?.trim();
        if (!key) {
          throw new HevyValidationError('Hevy API key is not configured');
        }
        return { apiKey: validateHevyApiKey(key), startConfigVersion: this.configVersion };
      });
      const user = await this.prisma.user.findFirst({ where: { id: userId, deletedAt: null } });
      if (!user) {
        throw new HevyValidationError(`Target lifter not found: ${userId}`);
      }

      const maxWorkoutPages = Math.min(20, Math.max(1, opts?.maxWorkoutPages ?? DEFAULT_WORKOUT_PAGES));
      try {
        const routines = await this.fetchAllRoutines(apiKey);
        const workouts = await this.fetchRecentWorkouts(apiKey, maxWorkoutPages);

        const latestByTemplate = new Map<
          string,
          { weightKg: number; reps: number | null; workoutAt: string | null; epochMs: number }
        >();

        const sortedWorkouts = [...workouts].sort(
          (a, b) =>
            parseIsoMs(b.start_time ?? b.end_time ?? b.updated_at ?? b.created_at) -
            parseIsoMs(a.start_time ?? a.end_time ?? a.updated_at ?? a.created_at)
        );
        for (const w of sortedWorkouts) {
          const ts = w.start_time ?? w.end_time ?? w.updated_at ?? w.created_at ?? null;
          const ms = parseIsoMs(ts);
          for (const ex of w.exercises ?? []) {
            const tid = (ex.exercise_template_id ?? '').trim();
            if (!tid) continue;
            const best = pickWorkingSet(ex.sets);
            if (!best || typeof best.weight_kg !== 'number') continue;
            const prev = latestByTemplate.get(tid);
            if (!prev || ms > prev.epochMs) {
              latestByTemplate.set(tid, {
                weightKg: best.weight_kg,
                reps: typeof best.reps === 'number' ? Math.round(best.reps) : null,
                workoutAt: ts,
                epochMs: ms,
              });
            }
          }
        }

        const routineExerciseMeta = new Map<string, HevyRoutineExercisePayload>();
        for (const r of routines) {
          for (const ex of r.exercises ?? []) {
            const tid = (ex.exercise_template_id ?? '').trim();
            if (tid && !routineExerciseMeta.has(tid)) {
              routineExerciseMeta.set(tid, ex);
            }
          }
        }

        let exerciseHistoryLookups = 0;
        for (const tid of routineExerciseMeta.keys()) {
          if (latestByTemplate.has(tid)) continue;
          exerciseHistoryLookups++;
          try {
            const entries = await this.fetchExerciseHistory(apiKey, tid);
            const weighted = entries.filter((e) => typeof e.weight_kg === 'number' && e.weight_kg > 0);
            const nonWarmup = weighted.filter(
              (e) => (e.set_type ?? e.type ?? 'normal').toLowerCase() !== 'warmup'
            );
            const pool = nonWarmup.length > 0 ? nonWarmup : weighted;
            let best: { weightKg: number; reps: number | null; workoutAt: string | null; epochMs: number } | null = null;
            for (const e of pool) {
              const ts = e.workout_start_time ?? e.workout_end_time ?? null;
              const ms = parseIsoMs(ts);
              if (!best || ms >= best.epochMs) {
                best = {
                  weightKg: e.weight_kg as number,
                  reps: typeof e.reps === 'number' ? Math.round(e.reps) : null,
                  workoutAt: ts,
                  epochMs: ms,
                };
              }
            }
            if (best) latestByTemplate.set(tid, best);
          } catch {
            // Non-fatal: fall back to routine template weight
          }
        }

        // Prefetch template metadata outside stateLock so concurrent edits aren't blocked on HTTP.
        const preExistingMappings = new Map(
          (await this.listMappings()).map((m) => [m.hevyTemplateId, m])
        );
        const prefetchedTemplates = new Map<string, HevyExerciseTemplatePayload | null>();
        for (const tid of routineExerciseMeta.keys()) {
          const existingMap = preExistingMappings.get(tid);
          if (!existingMap?.swonalExerciseId) {
            prefetchedTemplates.set(tid, await this.fetchExerciseTemplate(apiKey, tid));
          }
        }

        return await this.withStateLock(async () => {
          const existingExercises = await this.prisma.exercise.findMany({
            where: { deletedAt: null },
            orderBy: { name: 'asc' },
          });
          const allExerciseNames = await this.getAllExerciseNamesLower();
          // Re-read latest mappings under stateLock so concurrent manual edits are preserved.
          const existingMappings = new Map(
            (await this.listMappings()).map((m) => [m.hevyTemplateId, m])
          );
          const resolvedMappings = new Map<string, HevyExerciseMappingView>();
          let exercisesCreated = 0;

          for (const [tid, routineEx] of routineExerciseMeta.entries()) {
            const existingMap = existingMappings.get(tid);
            const latest = latestByTemplate.get(tid);
            const fallbackKg = pickWorkingSet(routineEx.sets)?.weight_kg ?? null;
            const effectiveKg = latest?.weightKg ?? fallbackKg;
            const sets = routineEx.sets ?? [];
            const hasDurationOnly =
              sets.length > 0 &&
              sets.every(
                (s) => (s.duration_seconds ?? 0) > 0 && s.reps == null && s.rep_range == null
              );
            const hasWeights = effectiveKg != null && effectiveKg > 0;
            const title = (routineEx.title ?? '').trim() || tid;

            let linkedEx = existingMap?.swonalExerciseId
              ? existingExercises.find((e) => e.id === existingMap.swonalExerciseId) ?? null
              : null;
            let isOffTonal = existingMap?.isOffTonal ?? false;
            let weightMode: HevyWeightMode = existingMap?.weightMode ?? 'per_arm';
            let equipment: string | null = existingMap?.hevyEquipment ?? null;
            let autoMapped = existingMap?.autoMapped ?? true;

            if (!linkedEx) {
              const tplMeta = prefetchedTemplates.get(tid) ?? null;
              equipment = tplMeta?.equipment ?? equipment;
              const inferred = inferHevyExerciseDefaults({
                title,
                equipment,
                hevyType: tplMeta?.type,
                primaryMuscleGroup: tplMeta?.primary_muscle_group,
                secondaryMuscleGroups: tplMeta?.secondary_muscle_groups,
                hasWeights,
                hasDurationOnly,
              });
              isOffTonal = existingMap ? existingMap.isOffTonal : inferred.isOffTonal;
              weightMode = existingMap ? existingMap.weightMode : inferred.weightMode;
              autoMapped = existingMap ? existingMap.autoMapped : true;

              const desiredPlace = isOffTonal ? 'off-tonal' : 'tonal';
              const samePlace = existingExercises.filter(
                (e) => (e.place ?? 'tonal').toLowerCase() === desiredPlace
              );
              const exactTitleMatch = samePlace.find(
                (e) => e.name.trim().toLowerCase() === title.toLowerCase()
              );
              const normTitle = normalizeExerciseName(title);
              const normMatches = normTitle
                ? samePlace.filter((e) => normalizeExerciseName(e.name) === normTitle)
                : [];
              linkedEx =
                exactTitleMatch ??
                normMatches.find((e) => e.accessory.toUpperCase() === inferred.accessory) ??
                (!isOffTonal && inferred.accessory === 'BAR' && normTitle
                  ? samePlace.find((e) => normalizeExerciseName(e.name) === `barbell ${normTitle}`) ?? null
                  : null) ??
                normMatches[0] ??
                null;

              if (!linkedEx) {
                let name = title;
                if (allExerciseNames.has(name.toLowerCase())) {
                  const suffix = isOffTonal ? ' (Off-Tonal)' : ' (Hevy)';
                  name = `${title}${suffix}`;
                  let n = 2;
                  while (allExerciseNames.has(name.toLowerCase())) {
                    name = `${title}${suffix} ${n++}`;
                  }
                }
                const arms = inferArmPositions(title);
                const created = await this.prisma.exercise.create({
                  data: {
                    name,
                    muscleGroup: inferred.muscleGroup,
                    muscleGroups: JSON.stringify(inferred.muscleGroups),
                    accessory: inferred.accessory,
                    ...arms,
                    unilateral: inferred.sides !== 'together',
                    sides: inferred.sides,
                    place: desiredPlace,
                    tracking: inferred.tracking,
                    notes: `Imported from Hevy (${tid})`,
                  },
                });
                existingExercises.push(created);
                allExerciseNames.add(created.name.trim().toLowerCase());
                linkedEx = created;
                exercisesCreated++;
              }
            }

            const computedLb = hevyKgToSwonalLb(effectiveKg, weightMode, isOffTonal);
            const saved = await this.upsertMapping({
              hevyTemplateId: tid,
              hevyTitle: title,
              hevyEquipment: equipment,
              hevyType: prefetchedTemplates.get(tid)?.type ?? existingMap?.hevyType ?? null,
              isDurationOnly: hasDurationOnly,
              swonalExerciseId: linkedEx.id,
              isOffTonal,
              weightMode,
              lastWeightKg: effectiveKg,
              lastWeightLb: computedLb,
              lastReps: latest?.reps ?? pickDefaultReps(sets),
              lastWorkoutAt: latest?.workoutAt ?? null,
              autoMapped,
            });
            resolvedMappings.set(tid, saved);
          }

          const exerciseById = new Map(existingExercises.map((e) => [e.id, e]));
          const nowIso = new Date().toISOString();
          let routinesCreated = 0;
          let routinesUpdated = 0;
          let weightsApplied = 0;

          for (const routine of routines) {
            const routineId = (routine.id ?? '').trim();
            const routineExercises = [...(routine.exercises ?? [])].sort(
              (a, b) => (a.index ?? 0) - (b.index ?? 0)
            );
            if (!routineId || routineExercises.length === 0) continue;

            const blocks: Array<{
              blockType: 'STRAIGHT_SET' | 'SUPERSET';
              restSeconds: number;
              items: Array<Record<string, unknown>>;
            }> = [];
            const itemHevyIds: string[][] = [];

            let i = 0;
            while (i < routineExercises.length) {
              const first = routineExercises[i];
              const group: HevyRoutineExercisePayload[] = [first];
              const ssId = first.superset_id ?? null;
              if (ssId != null) {
                let j = i + 1;
                while (j < routineExercises.length && routineExercises[j].superset_id === ssId) {
                  group.push(routineExercises[j]);
                  j++;
                }
                i = j;
              } else {
                i++;
              }

              const items: Array<Record<string, unknown>> = [];
              const blockHevyIds: string[] = [];
              let blockRest = 0;
              for (const ex of group) {
                const tid = (ex.exercise_template_id ?? '').trim();
                const map = resolvedMappings.get(tid);
                if (!map?.swonalExerciseId) continue;
                const swonalEx = exerciseById.get(map.swonalExerciseId);
                const allSets = ex.sets ?? [];
                const nonWarmup = allSets.filter((s) => (s.type ?? 'normal').toLowerCase() !== 'warmup');
                const workingSets = nonWarmup.length > 0 ? nonWarmup : allSets;
                const setCount = Math.min(20, Math.max(1, workingSets.length || 1));
                const durationOnly =
                  workingSets.length > 0 &&
                  workingSets.every(
                    (s) => (s.duration_seconds ?? 0) > 0 && s.reps == null && s.rep_range == null
                  );
                const targetSeconds = durationOnly
                  ? Math.min(
                      3600,
                      Math.max(1, workingSets.find((s) => (s.duration_seconds ?? 0) > 0)?.duration_seconds ?? 30)
                    )
                  : undefined;
                const targetReps = durationOnly
                  ? 1
                  : Math.min(500, Math.max(1, pickDefaultReps(workingSets) ?? 10));

                const fallbackLb = hevyKgToSwonalLb(
                  pickWorkingSet(workingSets)?.weight_kg,
                  map.weightMode,
                  map.isOffTonal
                );
                const resolvedWeightLb = map.lastWeightLb ?? fallbackLb;
                const isBodyweight = swonalEx?.accessory.toUpperCase() === 'BODYWEIGHT';
                let targetWeightLb: number;
                if (resolvedWeightLb != null && resolvedWeightLb > 0) {
                  weightsApplied++;
                  targetWeightLb = resolvedWeightLb;
                } else if ((map.isOffTonal && isBodyweight) || (durationOnly && map.isOffTonal)) {
                  targetWeightLb = 0;
                } else {
                  targetWeightLb = MIN_WEIGHT_LB;
                }

                const rest = Math.min(600, Math.max(0, Math.round(ex.rest_seconds ?? 0)));
                if (rest > blockRest) blockRest = rest;
                const note = buildExerciseNote(ex);

                items.push({
                  exerciseId: map.swonalExerciseId,
                  sets: setCount,
                  targetReps,
                  mode: 'standard',
                  modifierPct: 0,
                  targetWeightLb,
                  autoWeight: false,
                  hevyTemplateId: tid,
                  ...(targetSeconds != null ? { targetSeconds } : {}),
                  ...(note ? { note } : {}),
                });
                blockHevyIds.push(tid);
              }

              if (items.length > 0) {
                blocks.push({
                  blockType: items.length > 1 && ssId != null ? 'SUPERSET' : 'STRAIGHT_SET',
                  restSeconds: blockRest,
                  items,
                });
                itemHevyIds.push(blockHevyIds);
              }
            }

            if (blocks.length === 0) continue;

            const title = (routine.title ?? '').trim() || 'Hevy Routine';
            const description = `Synced from Hevy (${nowIso})`;
            const blocksJson = JSON.stringify(blocks);
            const itemHevyIdsJson: string | null = null;

            const outcome = await this.prisma.$transaction(async (tx) => {
              const linkRows = await tx.$queryRawUnsafe<RoutineLinkRow[]>(
                `
                SELECT l."hevyRoutineId", l."userId", l."swonalTemplateId", l."hevyTitle", l."hevyUpdatedAt", l."lastSyncedAt", l."itemHevyIdsJson"
                FROM "HevyRoutineLink" l
                JOIN "WorkoutTemplate" t ON t."id" = l."swonalTemplateId" AND t."deletedAt" IS NULL
                WHERE l."hevyRoutineId" = ? AND l."userId" = ?
                `,
                routineId,
                userId
              );

              let templateId: string;
              let wasUpdated = false;
              if (linkRows[0]) {
                await tx.workoutTemplate.update({
                  where: { id: linkRows[0].swonalTemplateId },
                  data: { name: title, description, blocksJson },
                });
                templateId = linkRows[0].swonalTemplateId;
                wasUpdated = true;
              } else {
                const created = await tx.workoutTemplate.create({
                  data: { userId, name: title, description, blocksJson },
                });
                templateId = created.id;
              }

              await tx.$executeRawUnsafe(
                `
                INSERT INTO "HevyRoutineLink" ("hevyRoutineId", "userId", "swonalTemplateId", "hevyTitle", "hevyUpdatedAt", "lastSyncedAt", "itemHevyIdsJson")
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT("hevyRoutineId", "userId") DO UPDATE SET
                  "swonalTemplateId" = excluded."swonalTemplateId",
                  "hevyTitle" = excluded."hevyTitle",
                  "hevyUpdatedAt" = excluded."hevyUpdatedAt",
                  "lastSyncedAt" = excluded."lastSyncedAt",
                  "itemHevyIdsJson" = excluded."itemHevyIdsJson"
                `,
                routineId,
                userId,
                templateId,
                title,
                routine.updated_at ?? null,
                nowIso,
                itemHevyIdsJson
              );
              return wasUpdated;
            });
            if (outcome) routinesUpdated++;
            else routinesCreated++;
          }

          const mappingsTotal = (await this.listMappings()).length;
          const summary: PersistedHevySyncSummary = {
            userId,
            routinesSynced: routinesCreated + routinesUpdated,
            routinesCreated,
            routinesUpdated,
            workoutsScanned: workouts.length,
            exerciseHistoryLookups,
            mappingsTotal,
            exercisesCreated,
            weightsApplied,
            syncedAt: nowIso,
          };
          if (this.configVersion === startConfigVersion) {
            const latestCfg = getRuntimeSettings().hevy ?? {};
            updateRuntimeSettings({
              hevy: { ...latestCfg, lastSyncedAt: nowIso, lastError: null, lastSyncSummary: summary },
            });
          }
          return summary;
        });
      } catch (err) {
        const msg = sanitizeHevyError(err, apiKey);
        await this.withStateLock(async () => {
          if (this.configVersion === startConfigVersion) {
            const latestCfg = getRuntimeSettings().hevy ?? {};
            updateRuntimeSettings({ hevy: { ...latestCfg, lastError: msg } });
          }
        });
        if (err instanceof HevyValidationError || err instanceof HevyApiError) {
          throw err;
        }
        throw new HevyApiError(msg);
      }
    });
  }

  private async propagateMappingToSyncedTemplates(
    previousExerciseId: string | null,
    updated: HevyExerciseMappingView
  ): Promise<void> {
    if (!updated.swonalExerciseId) return;
    const matchId = previousExerciseId ?? updated.swonalExerciseId;
    const [links, allMappings] = await Promise.all([
      this.prisma.$queryRawUnsafe<RoutineLinkRow[]>(
        `SELECT "hevyRoutineId", "userId", "swonalTemplateId", "hevyTitle", "hevyUpdatedAt", "lastSyncedAt", "itemHevyIdsJson" FROM "HevyRoutineLink"`
      ),
      this.listMappings(),
    ]);
    const hasAmbiguousOtherMapping = allMappings.some(
      (m) => m.hevyTemplateId !== updated.hevyTemplateId && m.swonalExerciseId === matchId
    );
    for (const link of links) {
      const tpl = await this.prisma.workoutTemplate.findFirst({
        where: { id: link.swonalTemplateId, deletedAt: null },
      });
      if (!tpl) continue;
      let blocks: Array<{ items?: Array<Record<string, unknown>> }>;
      try {
        blocks = JSON.parse(tpl.blocksJson);
      } catch {
        continue;
      }
      const hasPerItemIds = blocks.some((b) =>
        (b.items ?? []).some(
          (item) => typeof item.hevyTemplateId === 'string' && item.hevyTemplateId.trim().length > 0
        )
      );
      // Skip legacy routines without inline hevyTemplateId when multiple Hevy mappings share matchId.
      if (!hasPerItemIds && hasAmbiguousOtherMapping) continue;
      let changed = false;
      for (const block of blocks) {
        for (const item of block.items ?? []) {
          const matches = hasPerItemIds
            ? item.hevyTemplateId === updated.hevyTemplateId
            : item.exerciseId === matchId;
          if (matches) {
            const nextWeight = updated.lastWeightLb ?? item.targetWeightLb;
            if (item.exerciseId !== updated.swonalExerciseId || item.targetWeightLb !== nextWeight) {
              item.exerciseId = updated.swonalExerciseId;
              item.targetWeightLb = nextWeight;
              changed = true;
            }
          }
        }
      }
      if (changed) {
        await this.prisma.workoutTemplate.update({
          where: { id: tpl.id },
          data: { blocksJson: JSON.stringify(blocks) },
        });
      }
    }
  }

  // --- Read-Only Hevy HTTP GET Methods (NEVER POST/PUT/PATCH/DELETE) ---

  private async httpGetJson<T>(pathAndQuery: string, apiKey: string): Promise<T> {
    const resp = await this.fetchFn(`${this.baseUrl}${pathAndQuery}`, {
      method: 'GET',
      headers: {
        'api-key': apiKey,
        Accept: 'application/json',
      },
      redirect: 'manual',
    });
    if (!resp.ok) {
      if (resp.status === 401 || resp.status === 403) {
        throw new HevyApiError(`Hevy rejected the API key (HTTP ${resp.status})`, resp.status);
      }
      if (resp.status === 429) {
        throw new HevyApiError('Hevy API rate limit reached (HTTP 429)', 429);
      }
      throw new HevyApiError(`Hevy API request failed (HTTP ${resp.status})`, resp.status);
    }
    return (await resp.json()) as T;
  }

  private async fetchAllRoutines(apiKey: string): Promise<HevyRoutinePayload[]> {
    const out: HevyRoutinePayload[] = [];
    let page = 1;
    let pageCount = 1;
    while (page <= pageCount && page <= MAX_ROUTINE_PAGES) {
      const data = await this.httpGetJson<{
        page?: number;
        page_count?: number;
        routines?: HevyRoutinePayload[];
      }>(`/v1/routines?page=${page}&pageSize=${ROUTINES_PAGE_SIZE}`, apiKey);
      out.push(...(data.routines ?? []));
      pageCount = Math.max(1, data.page_count ?? 1);
      page++;
    }
    return out;
  }

  private async fetchRecentWorkouts(apiKey: string, maxPages: number): Promise<HevyWorkoutPayload[]> {
    const out: HevyWorkoutPayload[] = [];
    let page = 1;
    let pageCount = 1;
    while (page <= pageCount && page <= maxPages) {
      const data = await this.httpGetJson<{
        page?: number;
        page_count?: number;
        workouts?: HevyWorkoutPayload[];
      }>(`/v1/workouts?page=${page}&pageSize=${WORKOUTS_PAGE_SIZE}`, apiKey);
      out.push(...(data.workouts ?? []));
      pageCount = Math.max(1, data.page_count ?? 1);
      page++;
    }
    return out;
  }

  private async fetchExerciseHistory(
    apiKey: string,
    exerciseTemplateId: string
  ): Promise<HevyExerciseHistoryEntryPayload[]> {
    const data = await this.httpGetJson<{ exercise_history?: HevyExerciseHistoryEntryPayload[] }>(
      `/v1/exercise_history/${encodeURIComponent(exerciseTemplateId)}`,
      apiKey
    );
    return data.exercise_history ?? [];
  }

  private async fetchExerciseTemplate(
    apiKey: string,
    exerciseTemplateId: string
  ): Promise<HevyExerciseTemplatePayload | null> {
    try {
      return await this.httpGetJson<HevyExerciseTemplatePayload>(
        `/v1/exercise_templates/${encodeURIComponent(exerciseTemplateId)}`,
        apiKey
      );
    } catch (err) {
      if (err instanceof HevyApiError && err.statusCode === 404) {
        return null;
      }
      throw err;
    }
  }
}

export const hevyReadService = new HevyReadService();
