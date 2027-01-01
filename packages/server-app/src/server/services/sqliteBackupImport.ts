import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient, type TrainingProgramDay } from '@prisma/client';
import { unpackProgram, programRecord, programDeletionSchema } from './programs';
import { shelfSchema } from './programShelf';
import { parsePositionSet } from '../utils/armPositions';

const SQLITE_HEADER = Buffer.from('SQLite format 3\0', 'ascii');

export class SqliteBackupImportError extends Error {
  readonly statusCode: number;

  constructor(message: string, statusCode = 400) {
    super(message);
    this.name = 'SqliteBackupImportError';
    this.statusCode = statusCode;
  }
}

export type SqliteBackupSchemaFlavor = 'android-kiosk' | 'server-prisma';

export interface ExtractedSqliteBackup {
  sourceSchema: SqliteBackupSchemaFlavor;
  bundle: {
    version: number;
    exportedAt: string;
    users: Record<string, unknown>[];
    exercises: Record<string, unknown>[];
    programs: Record<string, unknown>[];
    programShelves: Record<string, unknown>[];
    programDeletions: Record<string, unknown>[];
    templates: Record<string, unknown>[];
    sessions: Record<string, unknown>[];
    setLogs: Record<string, unknown>[];
    personalRecords: Record<string, unknown>[];
    friends: Record<string, unknown>[];
  };
}

type RawRow = Record<string, unknown>;

function toNum(v: unknown, fallback = 0): number {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'bigint') return Number(v);
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return fallback;
}

function toNullableNum(v: unknown): number | null {
  if (v === null || v === undefined) return null;
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'bigint') return Number(v);
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return null;
}

function toNullableInt(v: unknown): number | null {
  const n = toNullableNum(v);
  return n === null ? null : Math.trunc(n);
}

function toBool(v: unknown, fallback = false): boolean {
  if (typeof v === 'boolean') return v;
  if (typeof v === 'number') return v !== 0;
  if (typeof v === 'bigint') return v !== 0n;
  if (typeof v === 'string') {
    const lower = v.trim().toLowerCase();
    if (lower === '1' || lower === 'true') return true;
    if (lower === '0' || lower === 'false') return false;
  }
  return fallback;
}

function toStr(v: unknown, fallback = ''): string {
  if (typeof v === 'string') return v;
  if (typeof v === 'number' || typeof v === 'bigint') return String(v);
  return fallback;
}

function toNullableStr(v: unknown): string | null {
  if (v === null || v === undefined) return null;
  if (typeof v === 'string') return v;
  if (typeof v === 'number' || typeof v === 'bigint') return String(v);
  return null;
}

/**
 * Prisma stores SQLite DateTime columns as integer epoch milliseconds (or ISO strings in older/raw
 * rows). Convert either representation into an ISO-8601 string.
 */
function toIsoString(v: unknown, fallbackIso?: string): string {
  if (v instanceof Date && !Number.isNaN(v.getTime())) return v.toISOString();
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) return new Date(v).toISOString();
  if (typeof v === 'bigint' && v > 0n) return new Date(Number(v)).toISOString();
  if (typeof v === 'string' && v.trim()) {
    const trimmed = v.trim();
    const asNum = Number(trimmed);
    if (Number.isFinite(asNum) && /^\d+$/.test(trimmed)) {
      return new Date(asNum).toISOString();
    }
    const parsed = new Date(trimmed);
    if (!Number.isNaN(parsed.getTime())) return parsed.toISOString();
  }
  return fallbackIso ?? new Date().toISOString();
}

function toNullableIsoString(v: unknown): string | null {
  if (v === null || v === undefined || v === '') return null;
  if (v instanceof Date && !Number.isNaN(v.getTime())) return v.toISOString();
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) return new Date(v).toISOString();
  if (typeof v === 'bigint' && v > 0n) return new Date(Number(v)).toISOString();
  if (typeof v === 'string' && v.trim()) {
    const trimmed = v.trim();
    const asNum = Number(trimmed);
    if (Number.isFinite(asNum) && /^\d+$/.test(trimmed)) {
      return new Date(asNum).toISOString();
    }
    const parsed = new Date(trimmed);
    if (!Number.isNaN(parsed.getTime())) return parsed.toISOString();
  }
  return null;
}

function toEpochMs(v: unknown, fallback = 0): number {
  if (v instanceof Date && !Number.isNaN(v.getTime())) return v.getTime();
  if (typeof v === 'number' && Number.isFinite(v)) return Math.max(0, Math.trunc(v));
  if (typeof v === 'bigint') return Math.max(0, Number(v));
  if (typeof v === 'string' && v.trim()) {
    const trimmed = v.trim();
    if (/^\d+$/.test(trimmed)) return Math.max(0, Number(trimmed));
    const parsed = new Date(trimmed);
    if (!Number.isNaN(parsed.getTime())) return Math.max(0, parsed.getTime());
  }
  return fallback;
}

function toNullableEpochMs(v: unknown): number | null {
  if (v === null || v === undefined || v === '') return null;
  if (v instanceof Date && !Number.isNaN(v.getTime())) return Math.max(0, v.getTime());
  if (typeof v === 'number' && Number.isFinite(v)) return v < 0 ? null : Math.trunc(v);
  if (typeof v === 'bigint') return v < 0n ? null : Number(v);
  if (typeof v === 'string' && v.trim()) {
    const trimmed = v.trim();
    if (/^\d+$/.test(trimmed)) return Number(trimmed);
    const parsed = new Date(trimmed);
    if (!Number.isNaN(parsed.getTime())) return Math.max(0, parsed.getTime());
  }
  return null;
}

function parseScheduleDaysJson(raw: unknown): number[] {
  if (typeof raw !== 'string' || !raw.trim()) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed)
      ? parsed.filter((d): d is number => Number.isInteger(d) && d >= 0 && d <= 6)
      : [];
  } catch {
    return [];
  }
}

/** A stored JSON column; the sync schema then checks what it is (anything unreadable is left out). */
function parseJsonOrNull(v: unknown): unknown {
  if (typeof v !== 'string') return null;
  try {
    return JSON.parse(v);
  } catch {
    return null;
  }
}

function parseWeekStart(v: unknown): number | null {
  const n = toNullableInt(v);
  return n !== null && n >= 1 && n <= 7 ? n : null;
}

const UNSAFE_CHECK_EXPRESSION =
  /\b(?:zeroblob|randomblob|hex|printf|group_concat|replace|substr|substring|unicode|char|json_[a-z_]*)\s*\(/i;

async function hardenUntrustedSqlite(client: PrismaClient): Promise<void> {
  // Prevent untrusted schema expressions, triggers, or virtual tables from executing during import.
  await client.$queryRawUnsafe(`PRAGMA trusted_schema = OFF`);
  await client.$queryRawUnsafe(`PRAGMA query_only = ON`);
  // Inspect sqlite_master before quick_check(1), since quick_check evaluates CHECK(...) expressions
  // across every table (including unused ones) and could otherwise hit allocation DoS expressions.
  const schemaRows = await client.$queryRawUnsafe<Array<{ name?: unknown; type?: unknown; sql?: unknown }>>(
    `SELECT name, type, sql FROM sqlite_master`
  );
  for (const r of schemaRows) {
    if (typeof r.sql !== 'string') continue;
    if (/^\s*CREATE\s+VIRTUAL\s+TABLE\b/i.test(r.sql)) {
      throw new SqliteBackupImportError(
        `Untrusted SQLite backup contains virtual table "${String(r.name ?? '')}".`
      );
    }
    if (/\bCHECK\s*\(/i.test(r.sql) && UNSAFE_CHECK_EXPRESSION.test(r.sql)) {
      throw new SqliteBackupImportError(
        `Untrusted SQLite backup contains unsafe CHECK expression in "${String(r.name ?? '')}".`
      );
    }
  }
  const check = await client.$queryRawUnsafe<Array<Record<string, unknown>>>(`PRAGMA quick_check(1)`);
  const firstVal = check[0] ? Object.values(check[0])[0] : null;
  if (typeof firstVal !== 'string' || firstVal.toLowerCase() !== 'ok') {
    throw new SqliteBackupImportError('Uploaded SQLite database failed integrity check.');
  }
}

async function listTables(client: PrismaClient): Promise<Set<string>> {
  const rows = await client.$queryRawUnsafe<Array<{ name?: unknown; sql?: unknown }>>(
    `SELECT name, sql FROM sqlite_master WHERE type = 'table'`
  );
  const out = new Set<string>();
  for (const r of rows) {
    if (typeof r.name !== 'string') continue;
    if (typeof r.sql === 'string' && /^\s*CREATE\s+VIRTUAL\s+TABLE\b/i.test(r.sql)) {
      throw new SqliteBackupImportError(`Untrusted SQLite backup contains virtual table "${r.name}".`);
    }
    out.add(r.name);
  }
  return out;
}

async function listColumns(client: PrismaClient, table: string): Promise<Set<string>> {
  const rows = await client.$queryRawUnsafe<Array<{ name?: unknown; hidden?: unknown }>>(
    `PRAGMA table_xinfo("${table}")`
  );
  const out = new Set<string>();
  for (const r of rows) {
    const hidden = Number(r.hidden ?? 0);
    if (hidden === 2 || hidden === 3) {
      throw new SqliteBackupImportError(
        `Untrusted SQLite backup table "${table}" contains generated columns.`
      );
    }
    if (typeof r.name === 'string' && hidden === 0) out.add(r.name);
  }
  return out;
}

/**
 * Selects rows from a table while casting SQLite 64-bit integers (such as epoch-ms timestamps)
 * to TEXT so Prisma's SQLite raw-query bridge never overflows on values > INT32_MAX.
 */
async function selectRowsSafe(
  client: PrismaClient,
  table: string,
  cols: Set<string>,
  whereClause = ''
): Promise<RawRow[]> {
  if (cols.size === 0) return [];
  const projection = Array.from(cols)
    .map((col) => {
      const q = `"${col.replace(/"/g, '""')}"`;
      return `CASE WHEN typeof(${q}) = 'integer' THEN CAST(${q} AS TEXT) ELSE ${q} END AS ${q}`;
    })
    .join(', ');
  return client.$queryRawUnsafe<RawRow[]>(`SELECT ${projection} FROM "${table}"${whereClause}`);
}

// Both SQLite layouts store ordered slots separately. Use the normal sync decoder for the plan.
async function readPrograms(client: PrismaClient, tables: Set<string>, android: boolean) {
  const rows = async (table: string) => tables.has(table)
    ? selectRowsSafe(client, table, await listColumns(client, table)) : [];
  const shelves = await rows(android ? 'program_shelves' : 'ProgramShelf');
  const programShelves = shelves.map(row => {
    const shelf = shelfSchema.parse(JSON.parse(toStr(row.data)));
    if (shelf.userId !== (android ? row.user_id : row.userId)) throw new SqliteBackupImportError('Invalid shelf owner');
    return shelf;
  });
  const slots = new Map<string, TrainingProgramDay[]>();
  for (const row of await rows(android ? 'training_program_days' : 'TrainingProgramDay')) {
    const programId = toStr(android ? row.program_id : row.programId);
    const days = slots.get(programId) ?? [];
    const week = toNum(row.week);
    const day = toNum(row.day);
    if (!Number.isInteger(week) || week < 1 || week > 52 || !Number.isInteger(day) || day < 1 || day > 7) {
      throw new SqliteBackupImportError('Invalid program slot');
    }
    days.push({ programId, week, day, templateId: toStr(android ? row.template_id : row.templateId) });
    slots.set(programId, days);
  }
  const plans = await rows(android ? 'training_programs' : 'TrainingProgram');
  const programs = plans.map(row => {
    if (android && row.plan_json) return programRecord.parse(JSON.parse(toStr(row.plan_json)));
    const id = toStr(row.id);
    const cadence = toNullableStr(row.cadence);
    const days = (slots.get(id) ?? []).sort((a, b) => a.week - b.week || a.day - b.day);
    for (const [i, slot] of days.entries()) {
      if (slot.day !== (days[i - 1]?.week === slot.week ? days[i - 1].day + 1 : 1)) {
        throw new SqliteBackupImportError('Missing or repeated program slot');
      }
    }
    return unpackProgram({
      id, days, userId: toStr(android ? row.user_id : row.userId), name: toStr(row.name),
      description: toNullableStr(row.description), level: toNullableStr(row.level),
      createdAt: new Date(toEpochMs(android ? row.created_at_ms : row.createdAt)),
      runJson: toNullableStr(android ? row.run_json : row.runJson),
      cadence: android && cadence ? JSON.stringify(cadence.split(',').map(Number)) : cadence,
    });
  });
  const deletions = await rows(android ? 'program_deletions' : 'ProgramDeletion');
  const programDeletions = deletions.map(row => programDeletionSchema.parse({
    id: toStr(row.id),
    userId: toStr(android ? row.user_id : row.userId),
    deletedAtMs: toNum(android ? row.deleted_at_ms : row.deletedAtMs),
  }));
  return { programs, programShelves, programDeletions };
}

async function readAndroidKioskDb(
  client: PrismaClient,
  tables: Set<string>
): Promise<ExtractedSqliteBackup['bundle']> {
  const users: Record<string, unknown>[] = [];
  if (tables.has('users')) {
    const cols = await listColumns(client, 'users');
    const rows = await selectRowsSafe(client, 'users', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const name = toStr(r.name);
      if (!id || !name) continue;
      users.push({
        id,
        name,
        avatarColor: toStr(r.avatar_color, '#3B82F6'),
        preferredMusicProvider: toStr(r.preferred_music_provider, 'spotify'),
        themeMode: toStr(r.theme_mode, 'dark'),
        accentColor: toStr(r.accent_color, '#00F0FF'),
        weightUnit: toStr(r.weight_unit, 'LB'),
        weekStart: parseWeekStart(r.week_start),
        screenPrefs: parseJsonOrNull(r.screen_prefs_json),
        screenPrefsUpdatedAtMs: toNullableEpochMs(r.screen_prefs_updated_at_ms),
        nostrPubKeyHex: toNullableStr(r.nostr_pub_key_hex),
        nostrNpub: toNullableStr(r.nostr_npub),
        nostrRelays: toNullableStr(r.nostr_relays_json),
        shareWorkouts: toBool(r.share_workouts, true),
        demoPipEnabled: toBool(r.demo_pip_enabled, true),
        createdAt: toIsoString(r.created_at),
        updatedAt: toIsoString(r.updated_at),
        updatedAtMs: toEpochMs(r.updated_at_ms),
        deletedAtMs: toNullableEpochMs(r.deleted_at_ms),
      });
    }
  }

  const exercises: Record<string, unknown>[] = [];
  if (tables.has('exercises')) {
    const cols = await listColumns(client, 'exercises');
    const rows = await selectRowsSafe(client, 'exercises', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const name = toStr(r.name);
      const muscleGroup = toStr(r.muscle_group);
      if (!id || !name || !muscleGroup) continue;
      exercises.push({
        id,
        name,
        muscleGroup,
        accessory: toStr(r.accessory, 'HANDLES'),
        recommendedHeight: Math.trunc(toNum(r.recommended_height, 4)),
        recommendedRotation: Math.trunc(toNum(r.recommended_rotation, 2)),
        recommendedAngle: Math.trunc(toNum(r.recommended_angle, 1)),
        allowedHeights: cols.has('allowed_heights') ? parsePositionSet(toNullableStr(r.allowed_heights)) : undefined,
        allowedRotations: cols.has('allowed_rotations') ? parsePositionSet(toNullableStr(r.allowed_rotations)) : undefined,
        allowedAngles: cols.has('allowed_angles') ? parsePositionSet(toNullableStr(r.allowed_angles)) : undefined,
        unilateral: toBool(r.unilateral, false),
        notes: toNullableStr(r.notes),
        mediaUrl: toNullableStr(r.media_url),
        muscleGroups: toNullableStr(r.muscle_groups),
        place: toNullableStr(r.place),
        sides: toNullableStr(r.sides),
        tracking: toNullableStr(r.tracking),
        catalogKey: toNullableStr(r.catalog_key),
        catalogRev: toNullableInt(r.catalog_rev),
        catalogHash: toNullableStr(r.catalog_hash),
        updatedAtMs: toEpochMs(r.updated_at_ms),
        deletedAtMs: toNullableEpochMs(r.deleted_at_ms),
      });
    }
  }

  const templates: Record<string, unknown>[] = [];
  if (tables.has('workout_templates')) {
    const cols = await listColumns(client, 'workout_templates');
    const rows = await selectRowsSafe(client, 'workout_templates', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.user_id);
      const name = toStr(r.name);
      if (!id || !userId || !name) continue;
      templates.push({
        id,
        userId,
        name,
        description: toNullableStr(r.description),
        blocksJson: toStr(r.blocks_json, '[]'),
        nativeBlocksJson: r.blocks_json === '[]' ? toNullableStr(r.native_blocks_json) : null,
        scheduleDays: parseScheduleDaysJson(r.schedule_days_json),
        createdAt: toIsoString(r.created_at),
        updatedAt: toIsoString(r.updated_at),
        updatedAtMs: toEpochMs(r.updated_at_ms),
        deletedAtMs: toNullableEpochMs(r.deleted_at_ms),
        ...(cols.has('archived_at_ms') ? { archivedAtMs: toNullableEpochMs(r.archived_at_ms) } : {}),
      });
    }
  }

  const sessions: Record<string, unknown>[] = [];
  if (tables.has('workout_sessions')) {
    const cols = await listColumns(client, 'workout_sessions');
    const whereClause = cols.has('prepared') ? ' WHERE COALESCE(prepared, 0) = 0' : '';
    const rows = await selectRowsSafe(client, 'workout_sessions', cols, whereClause);
    const hasEditMarks = cols.has('deleted_at_ms');
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.user_id);
      if (!id || !userId) continue;
      const updatedAtMs = toEpochMs(r.updated_at_ms);
      sessions.push({
        id,
        userId,
        templateId: toNullableStr(r.template_id),
        programClocks: JSON.parse(toStr(r.program_clocks, 'null')),
        startedAt: toIsoString(r.started_at),
        completedAt: toNullableIsoString(r.completed_at),
        ...(cols.has('paused_at') ? { pausedAt: toNullableIsoString(r.paused_at) } : {}),
        ...(cols.has('paused_step_index') ? { pausedStepIndex: toNullableInt(r.paused_step_index) } : {}),
        ...(cols.has('paused_exercise_id') ? { pausedExerciseId: toNullableStr(r.paused_exercise_id) } : {}),
        totalVolume: toNum(r.total_volume, 0),
        updatedAtMs,
        ...(hasEditMarks
          ? { deletedAtMs: toNullableEpochMs(r.deleted_at_ms), revisionMs: updatedAtMs }
          : {}),
        heartRateSummaryJson: toNullableStr(r.heart_rate_summary_json),
      });
    }
  }

  const setLogs: Record<string, unknown>[] = [];
  if (tables.has('set_logs')) {
    const cols = await listColumns(client, 'set_logs');
    const rows = await selectRowsSafe(client, 'set_logs', cols);
    const hasEditMarks = cols.has('deleted_at_ms');
    for (const r of rows) {
      const id = toStr(r.id);
      const sessionId = toStr(r.session_id);
      const exerciseId = toStr(r.exercise_id);
      if (!id || !sessionId || !exerciseId) continue;
      const updatedAtMs = toEpochMs(r.updated_at_ms);
      const userIdInferred = cols.has('user_id_inferred') && toBool(r.user_id_inferred, false);
      setLogs.push({
        id,
        sessionId,
        exerciseId,
        setNumber: Math.max(1, Math.trunc(toNum(r.set_number, 1))),
        mode: toStr(r.mode, 'standard'),
        modifierPct: Math.max(0, Math.min(100, Math.trunc(toNum(r.modifier_pct, 0)))),
        weightLb: Math.max(0, toNum(r.weight_lb, 0)),
        repsCompleted: Math.max(0, Math.trunc(toNum(r.reps_completed, 0))),
        volumeLb: Math.max(0, toNum(r.volume_lb, 0)),
        rpe: toNullableNum(r.rpe),
        assistedReps: toNullableInt(r.assisted_reps),
        assistedVolumeLb: toNullableNum(r.assisted_volume_lb),
        targetReps: toNullableInt(r.target_reps),
        targetWeightLb: toNullableNum(r.target_weight_lb),
        blockIndex: toNullableInt(r.block_index),
        stepIndex: toNullableInt(r.step_index),
        side: toNullableInt(r.side),
        timestamp: toIsoString(r.timestamp),
        updatedAtMs,
        userId: userIdInferred ? null : toNullableStr(r.user_id),
        ...(hasEditMarks
          ? { deletedAtMs: toNullableEpochMs(r.deleted_at_ms), revisionMs: updatedAtMs }
          : {}),
      });
    }
  }

  const personalRecords: Record<string, unknown>[] = [];
  if (tables.has('personal_records')) {
    const cols = await listColumns(client, 'personal_records');
    const rows = await selectRowsSafe(client, 'personal_records', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.user_id);
      const exerciseId = toStr(r.exercise_id);
      if (!id || !userId || !exerciseId) continue;
      personalRecords.push({
        id,
        userId,
        exerciseId,
        oneRepMaxEst: Math.max(0, toNum(r.one_rep_max_est, 0)),
        maxWeightLb: Math.max(0, toNum(r.max_weight_lb, 0)),
        updatedAt: toIsoString(r.updated_at),
        updatedAtMs: toEpochMs(r.updated_at_ms),
      });
    }
  }

  const friends: Record<string, unknown>[] = [];
  if (tables.has('friends')) {
    const cols = await listColumns(client, 'friends');
    const rows = await selectRowsSafe(client, 'friends', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.user_id);
      const npub = toStr(r.npub);
      const pubkeyHex = toStr(r.pubkey_hex);
      const displayName = toStr(r.display_name);
      if (!id || !userId || !npub || !pubkeyHex || !displayName) continue;
      friends.push({
        id,
        userId,
        npub,
        pubkeyHex,
        displayName,
        avatarUrl: toNullableStr(r.avatar_url),
        relaysJson: toNullableStr(r.relays_json),
        lastSeenAt: toNullableIsoString(r.last_seen_at),
        createdAt: toIsoString(r.created_at),
        updatedAt: toIsoString(r.updated_at),
        updatedAtMs: toEpochMs(r.updated_at_ms),
        deletedAtMs: toNullableEpochMs(r.deleted_at_ms),
      });
    }
  }

  return {
    version: 1,
    exportedAt: new Date().toISOString(),
    ...await readPrograms(client, tables, true),
    users,
    exercises,
    templates,
    sessions,
    setLogs,
    personalRecords,
    friends,
  };
}

async function readServerPrismaDb(
  client: PrismaClient,
  tables: Set<string>
): Promise<ExtractedSqliteBackup['bundle']> {
  const users: Record<string, unknown>[] = [];
  if (tables.has('User')) {
    const cols = await listColumns(client, 'User');
    const rows = await selectRowsSafe(client, 'User', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const name = toStr(r.name);
      if (!id || !name) continue;
      users.push({
        id,
        name,
        avatarColor: toStr(r.avatarColor, '#3B82F6'),
        preferredMusicProvider: toStr(r.preferredMusicProvider, 'spotify'),
        themeMode: toStr(r.themeMode, 'dark'),
        accentColor: toStr(r.accentColor, '#00F0FF'),
        weightUnit: toStr(r.weightUnit, 'LB'),
        weekStart: parseWeekStart(r.weekStart),
        screenPrefs: parseJsonOrNull(r.screenPrefsJson),
        screenPrefsUpdatedAtMs: toNullableEpochMs(r.screenPrefsUpdatedAtMs),
        nostrPubKeyHex: toNullableStr(r.nostrPubKeyHex),
        nostrNpub: toNullableStr(r.nostrNpub),
        nostrRelays: toNullableStr(r.nostrRelays),
        shareWorkouts: toBool(r.shareWorkouts, true),
        createdAt: toIsoString(r.createdAt),
        updatedAt: toIsoString(r.updatedAt),
        updatedAtMs: toEpochMs(r.updatedAt),
        deletedAtMs: toNullableEpochMs(r.deletedAt),
      });
    }
  }

  const exercises: Record<string, unknown>[] = [];
  if (tables.has('Exercise')) {
    const cols = await listColumns(client, 'Exercise');
    const rows = await selectRowsSafe(client, 'Exercise', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const name = toStr(r.name);
      const muscleGroup = toStr(r.muscleGroup);
      if (!id || !name || !muscleGroup) continue;
      exercises.push({
        id,
        name,
        muscleGroup,
        accessory: toStr(r.accessory, 'HANDLES'),
        recommendedHeight: Math.trunc(toNum(r.recommendedHeight, 4)),
        recommendedRotation: Math.trunc(toNum(r.recommendedRotation, 2)),
        recommendedAngle: Math.trunc(toNum(r.recommendedAngle, 1)),
        allowedHeights: cols.has('allowedHeights') ? parsePositionSet(toNullableStr(r.allowedHeights)) : undefined,
        allowedRotations: cols.has('allowedRotations') ? parsePositionSet(toNullableStr(r.allowedRotations)) : undefined,
        allowedAngles: cols.has('allowedAngles') ? parsePositionSet(toNullableStr(r.allowedAngles)) : undefined,
        unilateral: toBool(r.unilateral, false),
        notes: toNullableStr(r.notes),
        mediaUrl: toNullableStr(r.mediaUrl),
        muscleGroups: toNullableStr(r.muscleGroups),
        place: toNullableStr(r.place),
        sides: toNullableStr(r.sides),
        tracking: toNullableStr(r.tracking),
        catalogKey: toNullableStr(r.catalogKey),
        catalogRev: toNullableInt(r.catalogRev),
        catalogHash: toNullableStr(r.catalogHash),
        updatedAtMs: toEpochMs(r.updatedAt),
        deletedAtMs: toNullableEpochMs(r.deletedAt),
      });
    }
  }

  const templates: Record<string, unknown>[] = [];
  if (tables.has('WorkoutTemplate')) {
    const cols = await listColumns(client, 'WorkoutTemplate');
    const rows = await selectRowsSafe(client, 'WorkoutTemplate', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.userId);
      const name = toStr(r.name);
      if (!id || !userId || !name) continue;
      templates.push({
        id,
        userId,
        name,
        description: toNullableStr(r.description),
        blocksJson: toStr(r.blocksJson, '[]'),
        scheduleDays: parseScheduleDaysJson(r.scheduleDays),
        createdAt: toIsoString(r.createdAt),
        updatedAt: toIsoString(r.updatedAt),
        updatedAtMs: toEpochMs(r.updatedAt),
        deletedAtMs: toNullableEpochMs(r.deletedAt),
        ...(cols.has('archivedAt') ? { archivedAtMs: toNullableEpochMs(r.archivedAt) } : {}),
      });
    }
  }

  const sessions: Record<string, unknown>[] = [];
  if (tables.has('WorkoutSession')) {
    const cols = await listColumns(client, 'WorkoutSession');
    const rows = await selectRowsSafe(client, 'WorkoutSession', cols);
    const hasRevision = cols.has('revisionMs');
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.userId);
      if (!id || !userId) continue;
      const updatedAtMs = Math.max(
        toEpochMs(r.updatedAt),
        toEpochMs(r.completedAt ?? r.startedAt)
      );
      const revisionMs = hasRevision ? toNullableEpochMs(r.revisionMs) : null;
      sessions.push({
        id,
        userId,
        templateId: toNullableStr(r.templateId),
        programClocks: JSON.parse(toStr(r.programClocks, 'null')),
        startedAt: toIsoString(r.startedAt),
        completedAt: toNullableIsoString(r.completedAt),
        ...(cols.has('pausedAt') ? { pausedAt: toNullableIsoString(r.pausedAt) } : {}),
        ...(cols.has('pausedStepIndex') ? { pausedStepIndex: toNullableInt(r.pausedStepIndex) } : {}),
        ...(cols.has('pausedExerciseId') ? { pausedExerciseId: toNullableStr(r.pausedExerciseId) } : {}),
        totalVolume: toNum(r.totalVolume, 0),
        updatedAtMs,
        ...(cols.has('deletedAtMs')
          ? {
              deletedAtMs: toNullableEpochMs(r.deletedAtMs),
              revisionMs: revisionMs ?? toEpochMs(r.startedAt),
            }
          : {}),
        heartRateSummaryJson: toNullableStr(r.heartRateSummaryJson),
      });
    }
  }

  const setLogs: Record<string, unknown>[] = [];
  if (tables.has('SetLog')) {
    const cols = await listColumns(client, 'SetLog');
    const rows = await selectRowsSafe(client, 'SetLog', cols);
    const hasRevision = cols.has('revisionMs');
    for (const r of rows) {
      const id = toStr(r.id);
      const sessionId = toStr(r.sessionId);
      const exerciseId = toStr(r.exerciseId);
      if (!id || !sessionId || !exerciseId) continue;
      const updatedAtMs = Math.max(toEpochMs(r.updatedAt), toEpochMs(r.timestamp));
      const revisionMs = hasRevision ? toNullableEpochMs(r.revisionMs) : null;
      setLogs.push({
        id,
        sessionId,
        exerciseId,
        setNumber: Math.max(1, Math.trunc(toNum(r.setNumber, 1))),
        mode: toStr(r.mode, 'standard'),
        modifierPct: Math.max(0, Math.min(100, Math.trunc(toNum(r.modifierPct, 0)))),
        weightLb: Math.max(0, toNum(r.weightLb, 0)),
        repsCompleted: Math.max(0, Math.trunc(toNum(r.repsCompleted, 0))),
        volumeLb: Math.max(0, toNum(r.volumeLb, 0)),
        rpe: toNullableNum(r.rpe),
        assistedReps: toNullableInt(r.assistedReps),
        assistedVolumeLb: toNullableNum(r.assistedVolumeLb),
        targetReps: toNullableInt(r.targetReps),
        targetWeightLb: toNullableNum(r.targetWeightLb),
        blockIndex: toNullableInt(r.blockIndex),
        stepIndex: toNullableInt(r.stepIndex),
        side: toNullableInt(r.side),
        timestamp: toIsoString(r.timestamp),
        updatedAtMs,
        userId: toNullableStr(r.userId),
        ...(cols.has('deletedAtMs')
          ? {
              deletedAtMs: toNullableEpochMs(r.deletedAtMs),
              revisionMs: revisionMs ?? toEpochMs(r.timestamp),
            }
          : {}),
      });
    }
  }

  const personalRecords: Record<string, unknown>[] = [];
  if (tables.has('PersonalRecord')) {
    const cols = await listColumns(client, 'PersonalRecord');
    const rows = await selectRowsSafe(client, 'PersonalRecord', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.userId);
      const exerciseId = toStr(r.exerciseId);
      if (!id || !userId || !exerciseId) continue;
      personalRecords.push({
        id,
        userId,
        exerciseId,
        oneRepMaxEst: Math.max(0, toNum(r.oneRepMaxEst, 0)),
        maxWeightLb: Math.max(0, toNum(r.maxWeightLb, 0)),
        updatedAt: toIsoString(r.updatedAt),
        updatedAtMs: toEpochMs(r.updatedAt),
      });
    }
  }

  const friends: Record<string, unknown>[] = [];
  if (tables.has('Friend')) {
    const cols = await listColumns(client, 'Friend');
    const rows = await selectRowsSafe(client, 'Friend', cols);
    for (const r of rows) {
      const id = toStr(r.id);
      const userId = toStr(r.userId);
      const npub = toStr(r.npub);
      const pubkeyHex = toStr(r.pubkeyHex);
      const displayName = toStr(r.displayName);
      if (!id || !userId || !npub || !pubkeyHex || !displayName) continue;
      friends.push({
        id,
        userId,
        npub,
        pubkeyHex,
        displayName,
        avatarUrl: toNullableStr(r.avatarUrl),
        relaysJson: toNullableStr(r.relaysJson),
        lastSeenAt: toNullableIsoString(r.lastSeenAt),
        createdAt: toIsoString(r.createdAt),
        updatedAt: toIsoString(r.updatedAt),
        updatedAtMs: toEpochMs(r.updatedAt),
        deletedAtMs: toNullableEpochMs(r.deletedAt),
      });
    }
  }

  return {
    version: 1,
    exportedAt: new Date().toISOString(),
    ...await readPrograms(client, tables, false),
    users,
    exercises,
    templates,
    sessions,
    setLogs,
    personalRecords,
    friends,
  };
}

/**
 * Extracts a normalized RestoreBundle from an uploaded SQLite backup buffer.
 * Supports both Android Kiosk backups (snake_case tables: users, workout_sessions, set_logs, ...)
 * and Swonal Server Prisma backups (PascalCase tables: User, WorkoutSession, SetLog, ...).
 */
export async function extractRestoreBundleFromSqlite(
  dbBuffer: unknown
): Promise<ExtractedSqliteBackup> {
  if (!Buffer.isBuffer(dbBuffer)) {
    throw new SqliteBackupImportError('Uploaded file is empty or not a valid SQLite database.');
  }
  if (dbBuffer.byteLength < SQLITE_HEADER.byteLength) {
    throw new SqliteBackupImportError('Uploaded file is empty or not a valid SQLite database.');
  }
  if (!dbBuffer.subarray(0, SQLITE_HEADER.byteLength).equals(SQLITE_HEADER)) {
    throw new SqliteBackupImportError('Uploaded file does not have a valid SQLite 3 header.');
  }

  const tmpDir = await fs.promises.mkdtemp(path.join(os.tmpdir(), 'swonal-import-'));
  const tmpPath = path.join(tmpDir, 'backup.db');
  let sourcePrisma: PrismaClient | null = null;

  try {
    await fs.promises.writeFile(tmpPath, dbBuffer, { mode: 0o600, flag: 'wx' });
    sourcePrisma = new PrismaClient({
      datasources: { db: { url: `file:${tmpPath}` } },
    });

    await hardenUntrustedSqlite(sourcePrisma);
    const tables = await listTables(sourcePrisma);
    const isAndroidKiosk =
      tables.has('users') &&
      (tables.has('workout_sessions') || tables.has('exercises') || tables.has('workout_templates'));
    const isServerPrisma =
      tables.has('User') &&
      (tables.has('WorkoutSession') || tables.has('Exercise') || tables.has('WorkoutTemplate'));

    if (isAndroidKiosk) {
      return {
        sourceSchema: 'android-kiosk',
        bundle: await readAndroidKioskDb(sourcePrisma, tables),
      };
    }
    if (isServerPrisma) {
      return {
        sourceSchema: 'server-prisma',
        bundle: await readServerPrismaDb(sourcePrisma, tables),
      };
    }

    throw new SqliteBackupImportError(
      'Unrecognized SQLite backup schema: expected Android Kiosk (snake_case) or Swonal Server (Prisma) tables.'
    );
  } catch (err) {
    if (err instanceof SqliteBackupImportError) throw err;
    throw new SqliteBackupImportError(
      `Failed to read SQLite backup: ${err instanceof Error ? err.message : String(err)}`
    );
  } finally {
    await sourcePrisma?.$disconnect().catch(() => {});
    await fs.promises.rm(tmpDir, { recursive: true, force: true }).catch(() => {});
  }
}
