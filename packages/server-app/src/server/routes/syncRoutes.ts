import { randomUUID } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { newRun, runSchema } from '../services/programRun';
import { shelfSchema, syncShelf, unpackShelf } from '../services/programShelf';
import { exportCatalog, programCatalogFingerprint, programIds, receiveCatalog, recoverCatalogForSync } from '../services/catalogSync';
import { applyProgramDeletions, InvalidProgram, insertProgram, isProgramDeleted, programDeletionSchema, programRecord, retainPrior, unpackProgram, withDays } from '../services/programs';
import { Router, type Request } from 'express';
import { requiresProgramTargets, requiresProgramTargetsJson } from '../../routineCompatibility';
import { endDeletedActiveSession, sessionCoordinator } from '../services/sessionState';
import { z } from 'zod';
import { prisma } from '../db';
import { SetPlanSchema, setPlanColumns } from '../setPlan';
import { setVolumeLb, syncedAssistedColumns } from '../setVolume';
import { exerciseIdsInBlocks, findUnknownExerciseIds } from '../services/exerciseValidation';
import { isVideoPackMedia } from '../services/exerciseVideoImport';
import { recordKioskPushFailed, recordKioskSynced } from '../services/healthService';
import {
  clearPendingQueuedWorkout,
  getPendingQueuedWorkout,
} from '../mcp/mcpServer';
import { sweepOrphanedLifterRows } from '../services/lifterRows';
import {
  commitRestoreRuntimeSettings,
  getDemoPipEnabled,
  getLastRestoreAtMs,
  setDemoPipEnabled,
} from '../services/runtimeSettings';
import { readStoredScreenPrefs, SyncScreenPrefsField, SyncScreenPrefsRevisionField, toScreenPrefsRevision, type ScreenPrefs } from '../utils/screenPrefs';
import {
  clampHistoryMs,
  isNewerRevision,
  MAX_HISTORY_MS,
  recomputeSessionVolume,
  reconcileStoredRecords,
  sessionRevisionMs,
  setRevisionMs,
} from '../services/historyEdits';
import { storedSetTiming } from '../setTiming';
import { storedSetReps } from '../setReps';
import { storedSetTrace } from '../setTrace';
import { mergedCheckIn } from '../checkIn';
import { normalizeSyncedAllowedPositions, parsePositionSet } from '../utils/armPositions';
import {
  parseMuscleGroups,
  PLACES,
  MAX_MUSCLE_GROUPS,
  resolveMuscleGroupsWrite,
  resolveSidesWrite,
  SIDES,
  TRACKING,
} from '../utils/exerciseFields';

/**
 * Monotonic sync wire protocol version shared with Android Kiosk (`CloudSyncManager.SYNC_PROTOCOL_VERSION`).
 * Additive fields stay backward-compatible within the same version; bump only on breaking wire changes.
 */
export const SYNC_PROTOCOL_VERSION = 1;

const LEGACY_DEMO_SEED_USER_IDS = new Set([
  '11111111-1111-4111-8111-111111111111',
  '22222222-2222-4222-8222-222222222222',
]);

function isUntouchedDemoSeedUser(id: string, updatedAtMs: number): boolean {
  return LEGACY_DEMO_SEED_USER_IDS.has(id) && updatedAtMs <= 1;
}

type BroadcastFn = (payload: Record<string, unknown>) => void;

const SyncUserSchema = z.object({
  id: z.string().min(1).max(120),
  name: z.string().min(1).max(60),
  avatarColor: z.string().max(24).default('#3B82F6'),
  preferredMusicProvider: z.string().max(40).default('spotify'),
  themeMode: z.string().max(16).default('dark'),
  accentColor: z.string().max(24).default('#00F0FF'),
  weightUnit: z.string().max(8).default('LB'),
  // Optional + nullable: older kiosks omit it, and a missing value never resets the stored one.
  weekStart: z.number().int().min(1).max(7).nullable().optional(),
  // Workout Screen layout (utils/screenPrefs): optional, older peers omit it; missing, null or not a layout
  // keeps the stored one. Passed through as it is, cards and modes this server doesn't know included. It
  // merges by its own revision (screenPrefsUpdatedAtMs, newer wins), not the profile's updatedAtMs, so an
  // unrelated later profile edit on a kiosk never sends an old layout over a newer one.
  screenPrefs: SyncScreenPrefsField,
  screenPrefsUpdatedAtMs: SyncScreenPrefsRevisionField,
  nostrPubKeyHex: z.string().nullable().optional(),
  nostrNpub: z.string().nullable().optional(),
  nostrRelays: z.string().nullable().optional(),
  shareWorkouts: z.boolean().default(true),
  demoPipEnabled: z.boolean().optional(),
  createdAt: z.string().optional(),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
});

const SyncExerciseSchema = z.object({
  id: z.string().min(1).max(120),
  name: z.string().min(1).max(120),
  muscleGroup: z.string().min(1).max(60),
  accessory: z.string().max(32).default('HANDLES'),
  recommendedHeight: z.number().int().default(4),
  recommendedRotation: z.number().int().default(2),
  recommendedAngle: z.number().int().default(1),
  // Lenient on purpose: out-of-range values are dropped and recommended* is added on accept.
  // Omitted (older kiosks) = keep the stored set; new rows default to [].
  allowedHeights: z.array(z.number()).nullish(),
  allowedRotations: z.array(z.number()).nullish(),
  allowedAngles: z.array(z.number()).nullish(),
  unilateral: z.boolean().default(false),
  notes: z.string().nullable().optional(),
  mediaUrl: z.string().nullable().optional(),
  // Catalog fields (optional: older peers omit them). Absent, null or invalid = keep the stored value
  // on update, no value yet on create. muscleGroups also accepts the JSON text a kiosk stores. Entries
  // have muscleGroup's limit: the first one becomes muscleGroup, which a later push must still pass.
  muscleGroups: z
    .preprocess(parseJsonListOrPassThrough, z.array(z.string().max(60)).max(MAX_MUSCLE_GROUPS))
    .nullish()
    .catch(undefined),
  place: z.enum(PLACES).nullish().catch(undefined),
  sides: z.enum(SIDES).nullish().catch(undefined),
  tracking: z.enum(TRACKING).nullish().catch(undefined),
  // Built-in catalog bookkeeping (optional: older peers omit it; absent = keep the stored value).
  // Invalid values are treated as absent rather than failing the push.
  catalogKey: z.string().min(1).max(265).nullish().catch(undefined),
  catalogRev: z.number().int().min(1).nullish().catch(undefined),
  /** managedHash of the content the catalog last wrote to this row; null = none (keeps the stored one). */
  catalogHash: z.string().regex(/^[0-9a-f]{64}$/).nullish().catch(undefined),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
});

type SyncExercise = z.infer<typeof SyncExerciseSchema>;

/** A list, or the JSON text of one. */
function parseJsonListOrPassThrough(v: unknown): unknown {
  if (typeof v !== 'string') return v;
  try {
    return JSON.parse(v);
  } catch {
    return v;
  }
}

/**
 * The newer content fields of a synced exercise write (muscleGroups, place, sides, tracking), kept
 * consistent with muscleGroup and unilateral (exerciseFields.ts). Absent ones keep the stored value;
 * on a create (no stored row) they stay unset.
 */
function syncedExerciseFields(
  ex: SyncExercise,
  existing?: { muscleGroups: string | null; sides: string | null } | null
) {
  return {
    muscleGroup: ex.muscleGroup,
    ...resolveMuscleGroupsWrite({ muscleGroup: ex.muscleGroup, muscleGroups: ex.muscleGroups }, existing),
    unilateral: ex.unilateral,
    ...resolveSidesWrite({ sides: ex.sides, unilateral: ex.unilateral }, existing),
    ...(ex.place ? { place: ex.place } : {}),
    ...(ex.tracking ? { tracking: ex.tracking } : {}),
  };
}

/**
 * Catalog fields for a synced exercise write. Absent or null fields are left out, so an update keeps
 * the stored value. catalogKey is fill-only: a push can set it on a row where it is null, never change
 * or clear it. catalogRev and catalogHash (when set) travel with the row (last writer wins) unless the
 * row already belongs to another key. A null hash never clears a stored one (a peer whose catalog never
 * wrote the row doesn't undo what this one wrote; the kiosk pull does the same).
 * A row matched by name or key to a different server row takes none of them, unless it already holds
 * this catalog key: then rev and hash follow the content that won, as on an id match (and as in the
 * kiosk pull). So a catalog key never lands on a user's own exercise that shares a move's name.
 */
function syncedCatalogFields(
  ex: SyncExercise,
  existing?: { catalogKey: string | null } | null,
  matchedById = true
) {
  const sameKey = existing?.catalogKey != null && existing.catalogKey === ex.catalogKey;
  if (!matchedById && !sameKey) return {};
  const keyAllowed = !existing || existing.catalogKey === null || existing.catalogKey === ex.catalogKey;
  return {
    ...(ex.catalogKey && keyAllowed ? { catalogKey: ex.catalogKey } : {}),
    ...(ex.catalogRev && keyAllowed ? { catalogRev: ex.catalogRev } : {}),
    ...(ex.catalogHash != null && keyAllowed ? { catalogHash: ex.catalogHash } : {}),
  };
}

const SyncTemplateSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  name: z.string().min(1).max(120),
  description: z.string().nullable().optional(),
  blocksJson: z.string().default('[]'),
  // Portable sync exports carry native program targets here when blocksJson is left empty for older readers.
  nativeBlocksJson: z.string().nullable().optional(),
  scheduleDays: z.array(z.number().int().min(0).max(6)).default([]),
  createdAt: z.string().optional(),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
  // Archived (hidden from the main list, not deleted). null = not archived. Absent = a peer that
  // predates archiving: the stored value is kept, so its edits never un-archive a routine. A
  // negative value (the kiosk's "unknown" marker, never meant to be sent) counts as absent.
  archivedAtMs: z
    .number()
    .nullable()
    .optional()
    .transform((v) => (typeof v === 'number' && v < 0 ? undefined : v)),
});

// History edits (PR 14b). A peer that sends revisionMs knows about edits and deletion marks: its
// deletedAtMs is then authoritative (null = live), and its row wins over the stored one only when
// revisionMs is newer; an omitted deletedAtMs keeps the stored mark. A peer without revisionMs (an
// older kiosk) is append-only as before, so a missing field never resets an edit or a mark.
// Whole milliseconds only (truncated): kiosks decode both as integers (Long), so a fractional value
// stored here would make every kiosk's pull of the bundle fail. A value past the exact JSON integer
// range is refused; any other value past the end of year 9999 saturates to it (MAX_HISTORY_MS), where
// an equal revision still wins (isNewerRevision), so a kiosk's +1 repair of a saturated row applies.
// Pulls apply the same cap.
export { MAX_HISTORY_MS };
const wireMs = clampHistoryMs;
const wholeMs = z.number().nonnegative().max(Number.MAX_SAFE_INTEGER).transform(wireMs);
const historyEditFields = {
  deletedAtMs: wholeMs.nullable().optional(),
  revisionMs: wholeMs.nullable().optional(),
};

const SyncSessionSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  templateId: z.string().nullable().optional(),
  startedAt: z.string(),
  completedAt: z.string().nullable().optional(),
  totalVolume: z.number().default(0),
  updatedAtMs: z.number().nonnegative().default(0),
  ...historyEditFields,
  programClocks: z.record(z.string().uuid(), z.number().int().positive().max(8640000000000000)).nullish(),
  heartRateSummaryJson: z.string().max(4096).nullable().optional(),
  checkInJson: z.string().nullable().optional().catch(null),
});

/** A rating told after the set: only one the scale has. */
const toldRpe = (rpe: number | null | undefined): number | null => (rpe != null && rpe >= 1 && rpe <= 10 ? rpe : null);

const SyncSetLogSchema = z.object({
  id: z.string().min(1).max(120),
  sessionId: z.string().min(1).max(120),
  exerciseId: z.string().min(1).max(120),
  setNumber: z.number().int().min(1),
  mode: z.string().default('standard'),
  modifierPct: z.number().int().min(0).max(100).default(0),
  weightLb: z.number().min(0).max(500),
  repsCompleted: z.number().int().min(0).max(500),
  volumeLb: z.number().min(0).default(0),
  rpe: z.number().nullable().optional(),
  // Lighter reps an assist gave the set and their volume; missing/null from older kiosks = not measured.
  // Bounded when stored (setVolume.ts); a value that isn't a number is stored as null, never failing the push.
  assistedReps: z.number().int().nullable().optional().catch(null),
  assistedVolumeLb: z.number().nullable().optional().catch(null),
  timingJson: z.string().nullable().optional().catch(null),
  repsJson: z.string().nullable().optional().catch(null),
  traceJson: z.string().nullable().optional().catch(null),
  timestamp: z.string(),
  updatedAtMs: z.number().nonnegative().default(0),
  // The set's own lifter; missing/null from older kiosks (= the session's owner).
  userId: z.string().min(1).max(120).nullable().optional(),
  ...historyEditFields,
}).merge(SetPlanSchema);

const SyncPrSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  exerciseId: z.string().min(1).max(120),
  oneRepMaxEst: z.number().min(0),
  maxWeightLb: z.number().min(0),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
});

const SyncFriendSchema = z.object({
  id: z.string().min(1).max(120),
  userId: z.string().min(1).max(120),
  npub: z.string().min(1).max(128),
  pubkeyHex: z.string().min(1).max(128),
  displayName: z.string().min(1).max(80),
  avatarUrl: z.string().nullable().optional(),
  relaysJson: z.string().nullable().optional(),
  lastSeenAt: z.string().nullable().optional(),
  createdAt: z.string().optional(),
  updatedAt: z.string().optional(),
  updatedAtMs: z.number().nonnegative().default(0),
  deletedAtMs: z.number().nullable().optional(),
});

const SyncPushSchema = z.object({
  deviceId: z.string().max(120).default('tonal-kiosk'),
  pushedAtMs: z.number().nonnegative().default(0),
  users: z.array(SyncUserSchema).default([]),
  // Unchanged profiles of lifters the pushed sets record: created when missing, never merged.
  lifterProfiles: z.array(SyncUserSchema).default([]),
  exercises: z.array(SyncExerciseSchema).default([]),
  programShelves: z.array(shelfSchema).default([]),
  programDeletions: z.array(programDeletionSchema).default([]),
  // Validate identifiable programs separately so one malformed run cannot block unrelated history.
  programs: z.array(z.object({ id: z.string().min(1).max(128) }).passthrough()).default([]),
  templates: z.array(SyncTemplateSchema).default([]),
  sessions: z.array(SyncSessionSchema).default([]),
  setLogs: z.array(SyncSetLogSchema).default([]),
  personalRecords: z.array(SyncPrSchema).default([]),
  friends: z.array(SyncFriendSchema).default([]),
});

function parseScheduleDays(raw: string | null | undefined): number[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed)
      ? parsed.filter((d): d is number => Number.isInteger(d) && d >= 0 && d <= 6)
      : [];
  } catch {
    return [];
  }
}

function rewriteBlocksExerciseIds(
  blocksJson: string,
  remap: Record<string, string>
): string {
  if (Object.keys(remap).length === 0) return blocksJson;
  try {
    const parsed = JSON.parse(blocksJson);
    if (!Array.isArray(parsed)) return blocksJson;
    const mapped = parsed.map((blk: Record<string, unknown>) => {
      if (!Array.isArray(blk.items)) return blk;
      return {
        ...blk,
        items: blk.items.map((item: Record<string, unknown>) => {
          const oldId = typeof item.exerciseId === 'string' ? item.exerciseId : '';
          return {
            ...item,
            exerciseId: remap[oldId] ?? oldId,
          };
        }),
      };
    });
    return JSON.stringify(mapped);
  } catch {
    return blocksJson;
  }
}

function parseJsonOrNull(raw: string): unknown {
  try {
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

function hasWellFormedBlocks(value: unknown): boolean {
  return (
    Array.isArray(value) &&
    value.every(
      (blk) =>
        blk !== null &&
        typeof blk === 'object' &&
        Array.isArray((blk as { items?: unknown }).items) &&
        (blk as { items: unknown[] }).items.every((it) => it !== null && typeof it === 'object')
    )
  );
}

function toSafeDate(ms: number | null | undefined, fallback?: string): Date {
  if (typeof ms === 'number' && Number.isFinite(ms) && ms > 0) {
    return new Date(ms);
  }
  if (fallback) {
    const d = new Date(fallback);
    if (!Number.isNaN(d.getTime())) return d;
  }
  return new Date();
}

export interface SyncRouterDeps {
  broadcastToClients: BroadcastFn;
  notifyTonalSyncPoke?: (originDeviceId?: string) => void;
  isTonalSyncConnected?: () => boolean;
  /** Fail-safe WEIGHT OFF, sent when a pushed deletion ends the active workout. */
  disableResistance: () => Promise<boolean>;
}

export interface ApplySyncBundleOptions {
  /** 'restore' keeps referenced demo seed users and picks a fallback active user if none is set. */
  mode?: 'sync' | 'restore';
  /** Whether the sending client supports native program targets (defaults to true for server restores). */
  supportsProgramTargets?: boolean;
  staleProgramEpoch?: boolean;
  broadcastToClients?: BroadcastFn;
  notifyTonalSyncPoke?: (originDeviceId?: string) => void;
  disableResistance?: () => Promise<boolean>;
}

export interface ApplySyncBundleResult {
  exerciseIdRemap: Record<string, string>;
  acceptedCounts: {
    users: number;
    exercises: number;
    programs: number;
    programShelves: number;
    programDeletions: number;
    templates: number;
    sessions: number;
    setLogs: number;
    personalRecords: number;
    friends: number;
  };
  rejectedPrograms: string[];
  conflictingPrograms: string[];
  rejectedTemplates: Array<{ id: string; name: string; unknownExerciseIds: string[] }>;
}

export async function applySyncBundle(
  rawBody: unknown,
  options: ApplySyncBundleOptions = {}
): Promise<ApplySyncBundleResult> {
  const bundle = SyncPushSchema.parse(rawBody ?? {});
  const isRestore = options.mode === 'restore';
  const supportsProgramTargets = options.supportsProgramTargets ?? isRestore;
  const exerciseIdRemap: Record<string, string> = {};
  const acceptedCounts = {
    users: 0,
    exercises: 0,
    programShelves: 0,
    programDeletions: 0,
    programs: 0,
    templates: 0,
    sessions: 0,
    setLogs: 0,
    personalRecords: 0,
    friends: 0,
  };
  let programsChanged = false;
  const rejectedPrograms: string[] = [];
  const conflictingPrograms: string[] = [];
  const rejectedTemplates: Array<{ id: string; name: string; unknownExerciseIds: string[] }> = [];
  const pendingDemoPip: Array<[string, boolean]> = [];
  let sweptTemplates = 0;
  const deletedUserIds = new Set<string>();
  // Profiles whose Workout Screen layout this bundle changed (live ones only), for the Companion.
  const screenPrefsStored = new Map<string, ScreenPrefs>();
  // The bundle's layout and its revision when it is newer than [current]'s (a value with no revision is the oldest).
  const newerLayout = (
    u: (typeof bundle.users)[number],
    current: { screenPrefsUpdatedAtMs: number | null } | null
  ) => {
    if (!u.screenPrefs) return null;
    const at = u.screenPrefsUpdatedAtMs ?? 0;
    const stored = toScreenPrefsRevision(current?.screenPrefsUpdatedAtMs);
    if (stored !== undefined && at <= stored) return null;
    return { screenPrefsJson: JSON.stringify(u.screenPrefs), screenPrefsUpdatedAtMs: at, screenPrefsChangedAt: new Date() };
  };
  const noteLayoutChange = (
    u: (typeof bundle.users)[number],
    layout: { screenPrefsJson: string } | null,
    before: { screenPrefsJson: string | null } | null,
    deleted: boolean
  ) => {
    if (layout && u.screenPrefs && !deleted && layout.screenPrefsJson !== before?.screenPrefsJson) {
      screenPrefsStored.set(u.id, u.screenPrefs);
    }
  };
  const restoreUpdatedAt = (updatedAtMs: number): { updatedAt?: Date } =>
    isRestore ? { updatedAt: new Date(Math.min(updatedAtMs, Date.now())) } : {};
  const referencedUserIds = isRestore
    ? new Set<string>([
        ...bundle.programShelves.map((p) => p.userId),
        ...bundle.programs.map((p) => p.userId).filter((id): id is string => typeof id === 'string'),
        ...bundle.templates.map((t) => t.userId),
        ...bundle.sessions.map((s) => s.userId),
        ...bundle.setLogs.map((l) => l.userId).filter((id): id is string => Boolean(id)),
        ...bundle.personalRecords.map((p) => p.userId),
        ...bundle.friends.map((f) => f.userId),
      ])
    : null;

  await prisma.$transaction(
    async (tx) => {
      // 1. Users (LWW)
      // keepVersion: store the snapshot's own version instead of the insert time, so it never wins
      // last-write-wins over a newer edit on the kiosk that sent it.
      const createUser = async (u: (typeof bundle.users)[number], keepVersion = false) => {
        await tx.user.create({
          data: {
            // Capped at the server's now: a snapshot from a kiosk whose clock runs ahead must not
            // set a future version that later real edits and deletions lose to.
            ...(keepVersion
              ? { updatedAt: new Date(Math.min(u.updatedAtMs, Date.now())) }
              : restoreUpdatedAt(u.updatedAtMs)),
            id: u.id,
            name: u.name,
            avatarColor: u.avatarColor,
            preferredMusicProvider: u.preferredMusicProvider,
            themeMode: u.themeMode,
            accentColor: u.accentColor,
            weightUnit: u.weightUnit,
            weekStart: u.weekStart ?? null,
            ...(newerLayout(u, null) ?? {}),
            nostrPubKeyHex: u.nostrPubKeyHex ?? null,
            nostrNpub: u.nostrNpub ?? null,
            nostrRelays: u.nostrRelays ?? null,
            shareWorkouts: u.shareWorkouts,
            createdAt: toSafeDate(null, u.createdAt),
            deletedAt: u.deletedAtMs ? new Date(u.deletedAtMs) : null,
          },
        });
        if (u.deletedAtMs) {
          deletedUserIds.add(u.id);
        } else {
          deletedUserIds.delete(u.id);
        }
        const demoPipVal = u.demoPipEnabled ?? true;
        if (isRestore) {
          pendingDemoPip.push([u.id, demoPipVal]);
        } else {
          // Demo-PiP lives in the runtime settings file. Written inside the transaction on purpose: if
          // the write fails, the push rolls back and the kiosk's retry creates the profile and its
          // setting together (after a commit, a retry would find the profile and skip it).
          setDemoPipEnabled(u.id, demoPipVal);
        }
        noteLayoutChange(u, newerLayout(u, null), null, !!u.deletedAtMs);
        acceptedCounts.users += 1;
      };
      for (const u of bundle.users) {
        // A backup's starter profile with a Workout Screen layout is restored: the layout is the lifter's.
        const restoresLayout = isRestore && u.screenPrefs !== undefined;
        if (isUntouchedDemoSeedUser(u.id, u.updatedAtMs) && !restoresLayout && !referencedUserIds?.has(u.id)) {
          // Nothing of an untouched starter profile is taken but its layout, into a profile the server has.
          if (u.screenPrefs === undefined) continue;
          const starter = await tx.user.findUnique({ where: { id: u.id } });
          const layout = starter && !starter.deletedAt ? newerLayout(u, starter) : null;
          if (starter && layout) {
            await tx.user.update({ where: { id: u.id }, data: { ...layout, updatedAt: starter.updatedAt } });
            noteLayoutChange(u, layout, starter, false);
          }
          continue;
        }
        const existing = await tx.user.findUnique({ where: { id: u.id } });
        const deletedAt = u.deletedAtMs ? new Date(u.deletedAtMs) : null;
        if (!existing) {
          await createUser(u);
        } else if (u.updatedAtMs >= existing.updatedAt.getTime()) {
          const layout = newerLayout(u, existing);
          await tx.user.update({
            where: { id: u.id },
            data: {
              ...restoreUpdatedAt(u.updatedAtMs),
              name: u.name,
              avatarColor: u.avatarColor,
              preferredMusicProvider: u.preferredMusicProvider,
              themeMode: u.themeMode,
              accentColor: u.accentColor,
              weightUnit: u.weightUnit,
              ...(u.weekStart != null ? { weekStart: u.weekStart } : {}),
              ...(layout ?? {}),
              ...(u.nostrPubKeyHex ? { nostrPubKeyHex: u.nostrPubKeyHex } : {}),
              ...(u.nostrNpub ? { nostrNpub: u.nostrNpub } : {}),
              ...(u.nostrRelays ? { nostrRelays: u.nostrRelays } : {}),
              shareWorkouts: u.shareWorkouts,
              deletedAt,
            },
          });
          if (deletedAt) {
            deletedUserIds.add(u.id);
          } else {
            deletedUserIds.delete(u.id);
          }
          if (u.demoPipEnabled !== undefined) {
            if (isRestore) {
              pendingDemoPip.push([u.id, u.demoPipEnabled]);
            } else {
              setDemoPipEnabled(u.id, u.demoPipEnabled);
            }
          }
          noteLayoutChange(u, layout, existing, deletedAt != null);
          acceptedCounts.users += 1;
        } else {
          // The server's profile is newer, but the layout merges on its own: a newer one is still stored. The
          // profile's updatedAt stays (a layout write must not win profile last-writer-wins over a kiosk's
          // later edit of its other fields); screenPrefsChangedAt brings it into other kiosks' delta pulls, and
          // its screen_prefs_updated broadcast pokes them.
          const layout = newerLayout(u, existing);
          if (layout) {
            await tx.user.update({ where: { id: u.id }, data: { ...layout, updatedAt: existing.updatedAt } });
            noteLayoutChange(u, layout, existing, existing.deletedAt != null);
          }
        }
      }
      // Lifter profiles: only a missing one is created (deleted ones included), at its own version,
      // so a set can store its lifter; an unchanged snapshot never overwrites a profile the server
      // has. Peers get it with the sets that name it (pull adds profiles its sets reference).
      for (const u of bundle.lifterProfiles) {
        if (!(await tx.user.findUnique({ where: { id: u.id }, select: { id: true } }))) await createUser(u, true);
      }

      // 2. Exercises (match by id, then unique name, then catalog key; build canonical remap)
      for (const ex of bundle.exercises) {
        const byId = await tx.exercise.findUnique({ where: { id: ex.id } });
        const byName = !byId
          ? await tx.exercise.findUnique({ where: { name: ex.name } })
          : null;
        // A built-in this server holds under another id (older installs keep their own ids, or the
        // owner renamed it) is the same move: merge into it instead of adding a second row with that
        // key. Live row first, then the newest.
        const byKey = !byId && !byName && ex.catalogKey
          ? await tx.exercise.findFirst({
              where: { catalogKey: ex.catalogKey },
              orderBy: [{ deletedAt: { sort: 'asc', nulls: 'first' } }, { updatedAt: 'desc' }],
            })
          : null;
        const matched = byName ?? byKey;
        const existing = byId ?? matched;
        const deletedAt = ex.deletedAtMs ? new Date(ex.deletedAtMs) : null;

        if (matched && matched.id !== ex.id) {
          exerciseIdRemap[ex.id] = matched.id;
        }

        if (!existing) {
          await tx.exercise.create({
            data: {
              ...restoreUpdatedAt(ex.updatedAtMs),
              id: ex.id,
              name: ex.name,
              accessory: ex.accessory,
              recommendedHeight: ex.recommendedHeight,
              recommendedRotation: ex.recommendedRotation,
              recommendedAngle: ex.recommendedAngle,
              ...normalizeSyncedAllowedPositions(ex),
              ...syncedExerciseFields(ex),
              notes: ex.notes ?? null,
              mediaUrl: isVideoPackMedia(ex.mediaUrl) ? null : ex.mediaUrl ?? null,
              ...syncedCatalogFields(ex),
              deletedAt,
            },
          });
          acceptedCounts.exercises += 1;
        } else if (ex.updatedAtMs >= existing.updatedAt.getTime()) {
          const nameConflict = existing.name !== ex.name
            ? await tx.exercise.findFirst({ where: { name: ex.name, NOT: { id: existing.id } } })
            : null;
          await tx.exercise.update({
            where: { id: existing.id },
            data: {
              ...restoreUpdatedAt(ex.updatedAtMs),
              ...(nameConflict ? {} : { name: ex.name }),
              accessory: ex.accessory,
              recommendedHeight: ex.recommendedHeight,
              recommendedRotation: ex.recommendedRotation,
              recommendedAngle: ex.recommendedAngle,
              ...normalizeSyncedAllowedPositions(ex, existing),
              ...syncedExerciseFields(ex, existing),
              notes: ex.notes ?? null,
              mediaUrl: isVideoPackMedia(ex.mediaUrl) ? existing.mediaUrl : ex.mediaUrl ?? null,
              ...syncedCatalogFields(ex, existing, existing.id === ex.id),
              deletedAt,
            },
          });
          acceptedCounts.exercises += 1;
        }
      }

      // 3. Templates (LWW + rewrite remapped exercise IDs).
      // A live template that references an exercise this server has never seen is skipped and
      // reported in rejectedTemplates, instead of failing the push (which would also drop its
      // sessions and sets). Soft-deleted exercises still count as known: sync mirrors the
      // device's state, and a routine whose exercise was deleted later is handled at run time.
      // Indexed by position, not template id: a push may repeat an id, and each entry is checked
      // against its own blocks.
      const resolveTemplateBlocks = (tpl: (typeof bundle.templates)[number]) =>
        isRestore && tpl.nativeBlocksJson ? tpl.nativeBlocksJson : tpl.blocksJson;
      const templateExerciseIds = bundle.templates.map((tpl) =>
        tpl.deletedAtMs
          ? []
          : exerciseIdsInBlocks(
              parseJsonOrNull(rewriteBlocksExerciseIds(resolveTemplateBlocks(tpl), exerciseIdRemap))
            )
      );
      const unknownExerciseIds = new Set(
        await findUnknownExerciseIds(Array.from(new Set(templateExerciseIds.flat())), {
          db: tx,
          includeDeleted: true,
        })
      );
      for (const [tplIdx, tpl] of bundle.templates.entries()) {
        const existing = await tx.workoutTemplate.findUnique({ where: { id: tpl.id } });
        const cleanBlocks = rewriteBlocksExerciseIds(resolveTemplateBlocks(tpl), exerciseIdRemap);
        // Template ownership is immutable, including for override and extra workouts.
        if ((existing && existing.userId !== tpl.userId) ||
            (!supportsProgramTargets && (requiresProgramTargetsJson(cleanBlocks) ||
              (existing && requiresProgramTargetsJson(existing.blocksJson))))) {
          rejectedTemplates.push({ id: tpl.id, name: tpl.name, unknownExerciseIds: [] });
          continue;
        }
        const scheduleStr = JSON.stringify(tpl.scheduleDays);
        const deletedAt = tpl.deletedAtMs ? new Date(tpl.deletedAtMs) : null;
        const archivedAt =
          tpl.archivedAtMs === undefined ? undefined : tpl.archivedAtMs === null ? null : new Date(tpl.archivedAtMs);
        const missing = templateExerciseIds[tplIdx].filter((id) => unknownExerciseIds.has(id));
        const wouldWrite = !existing || tpl.updatedAtMs >= existing.updatedAt.getTime();
        if (wouldWrite && !tpl.deletedAtMs && !hasWellFormedBlocks(parseJsonOrNull(cleanBlocks))) {
          rejectedTemplates.push({ id: tpl.id, name: tpl.name, unknownExerciseIds: [] });
          continue;
        }
        if (wouldWrite && missing.length > 0) {
          rejectedTemplates.push({ id: tpl.id, name: tpl.name, unknownExerciseIds: missing });
          continue;
        }
        if (!existing) {
          if (isRestore) {
            const ownerExists = await tx.user.findUnique({ where: { id: tpl.userId }, select: { id: true } });
            if (!ownerExists) continue;
          }
          await tx.workoutTemplate.create({
            data: {
              ...restoreUpdatedAt(tpl.updatedAtMs),
              id: tpl.id,
              userId: tpl.userId,
              name: tpl.name,
              description: tpl.description ?? null,
              blocksJson: cleanBlocks,
              scheduleDays: scheduleStr,
              createdAt: toSafeDate(null, tpl.createdAt),
              deletedAt,
              archivedAt: archivedAt ?? null,
            },
          });
          acceptedCounts.templates += 1;
        } else if (tpl.updatedAtMs >= existing.updatedAt.getTime()) {
          await tx.workoutTemplate.update({
            where: { id: tpl.id },
            data: {
              ...restoreUpdatedAt(tpl.updatedAtMs),
              name: tpl.name,
              description: tpl.description ?? null,
              blocksJson: cleanBlocks,
              scheduleDays: scheduleStr,
              deletedAt,
              ...(archivedAt !== undefined ? { archivedAt } : {}),
            },
          });
          acceptedCounts.templates += 1;
        }
      }

      // A deletion is final, even when this POST also contains an older copy of the program.
      if (await applyProgramDeletions(tx, bundle.programDeletions)) programsChanged = true;
      acceptedCounts.programDeletions = bundle.programDeletions.length;
      for (const shelf of bundle.programShelves) {
        if (isRestore) {
          const ownerExists = await tx.user.findUnique({ where: { id: shelf.userId }, select: { id: true } });
          if (!ownerExists) continue;
        }
        await syncShelf(tx, shelf);
        acceptedCounts.programShelves++;
      }
      const rejectedParents = new Set(rejectedTemplates.map((row) => row.id));
      // Older peers can send both halves of a switch in either order.
      // A failed activation must not retire the previous run for that lifter.
      const blockedClosures = new Set<string>();
      // Older kiosks omit this precondition. A stale kiosk keeps closures dirty and
      // replays the replacement first using the epoch returned by this response.
      const staleEpoch = options.staleProgramEpoch;
      const plans = bundle.programs.map(candidate => ({ candidate, parsed: programRecord.safeParse(candidate) }));
      for (const { candidate, parsed } of plans) {
        if (!parsed.success && typeof candidate.userId === 'string') blockedClosures.add(candidate.userId);
      }
      const closing = ({ parsed }: typeof plans[number]) =>
        parsed.success && parsed.data.run && parsed.data.run.status !== 'active' ? 1 : 0;
      for (const { candidate, parsed } of plans.sort((a, b) => closing(a) - closing(b))) {
        if (!parsed.success) {
          rejectedPrograms.push(candidate.id);
          continue;
        }
        const plan = parsed.data;
        if (await isProgramDeleted(tx, plan.id, plan.userId)) {
          // A stale writer may have advanced its pull cursor past the original deletion.
          // Republish the mark so that it can reconcile on its next incremental pull.
          await tx.programDeletion.update({
            where: { id_userId: { id: plan.id, userId: plan.userId } },
            data: { receivedAt: new Date() },
          });
          rejectedPrograms.push(plan.id);
          conflictingPrograms.push(plan.id);
          if (!plan.run || plan.run.status === 'active') blockedClosures.add(plan.userId);
          programsChanged = true;
          continue;
        }
        const activation = !plan.run || plan.run.status === 'active';
        const reject = () => {
          rejectedPrograms.push(plan.id);
          if (activation) blockedClosures.add(plan.userId);
        };
        const dependency = plan.run?.activationDependency;
        if (!activation && dependency) {
          const replacement = await tx.trainingProgram.findFirst({ where: { id: dependency.id, userId: plan.userId } });
          const run = replacement?.runJson ? runSchema.parse(JSON.parse(replacement.runJson)) : null;
          if (!replacement || await isProgramDeleted(tx, dependency.id, plan.userId) || !run ||
              run.revision < dependency.revision || (run.status !== 'active' && !run.windows.length)) {
            conflictingPrograms.push(plan.id);
            reject();
            continue;
          }
        }
        if (!activation && (staleEpoch || blockedClosures.has(plan.userId))) {
          reject();
          continue;
        }
        const parents = [...plan.weeks.flat(), ...Object.values(plan.run?.overrides ?? {}),
          ...Object.values(plan.run?.extraTemplates ?? {})];
        if (parents.some((id) => rejectedParents.has(id))) {
          reject();
          continue;
        }
        try {
          if (await insertProgram(tx, plan, true)) {
            programsChanged = true;
          } else if (plan.run) {
            // Only an identical replay is safe to acknowledge. A stale edit needs reconciliation.
            const row = await tx.trainingProgram.findUniqueOrThrow({
              where: { id: plan.id }, select: { runJson: true, createdAt: true },
            });
            const stored = row.runJson
              ? runSchema.parse(JSON.parse(row.runJson))
              : newRun(plan.id, row.createdAt.getTime());
            if (stored.revision > plan.run.revision || !isDeepStrictEqual(
              { ...stored, libraryId: stored.libraryId ?? null },
              { ...plan.run, prior: retainPrior(stored.prior, plan.run.prior), priorExclusions: retainPrior(stored.priorExclusions, plan.run.priorExclusions), libraryId: plan.run.libraryId ?? null },
            )) {
              conflictingPrograms.push(plan.id);
              reject();
              continue;
            }
          }
          acceptedCounts.programs++;
        } catch (error) {
          // Validation runs before any program write. Storage failures must still roll back.
          if (!(error instanceof InvalidProgram)) throw error;
          reject();
        }
      }

      // 4. Sessions (idempotent upsert, preserve completedAt; the deletion mark is update-if-newer)
      const volumeSessions = new Set<string>();
      for (const s of bundle.sessions) {
        const editAware = s.revisionMs != null;
        const existing = await tx.workoutSession.findUnique({ where: { id: s.id } });
        const validTemplate = s.templateId
          ? await tx.workoutTemplate.findUnique({ where: { id: s.templateId }, select: { id: true } })
          : null;
        if (!existing) {
          if (isRestore) {
            const ownerExists = await tx.user.findUnique({ where: { id: s.userId }, select: { id: true } });
            if (!ownerExists) continue;
          }
          await tx.workoutSession.create({
            data: {
              id: s.id,
              userId: s.userId,
              templateId: validTemplate ? s.templateId : null,
              startedAt: toSafeDate(null, s.startedAt),
              completedAt: s.completedAt ? toSafeDate(null, s.completedAt) : null,
              totalVolume: s.totalVolume,
              deletedAtMs: editAware ? (s.deletedAtMs ?? null) : null,
              revisionMs: editAware ? s.revisionMs : null,
              programClocks: JSON.stringify(s.programClocks ?? null),
              heartRateSummaryJson: s.heartRateSummaryJson ?? null,
              checkInJson: mergedCheckIn(null, s.checkInJson),
            },
          });
          acceptedCounts.sessions += 1;
        } else {
          const newer = editAware && isNewerRevision(s.revisionMs, sessionRevisionMs(existing));
          await tx.workoutSession.update({
            where: { id: s.id },
            data: {
              // Backfill a legacy copy once. An explicit empty map is a recorded standalone workout.
              ...(existing.userId === s.userId && s.programClocks != null &&
                (existing.programClocks == null || existing.programClocks === 'null') &&
                (!existing.templateId || !s.templateId || existing.templateId === s.templateId)
                ? { programClocks: JSON.stringify(s.programClocks) } : {}),
              // A legacy server could previously have stored this session without its native routine.
              ...(existing.templateId === null && existing.userId === s.userId && validTemplate
                ? { templateId: validTemplate.id } : {}),
              completedAt:
                existing.completedAt ??
                (s.completedAt ? toSafeDate(null, s.completedAt) : null),
              // Recomputed from the live sets below when the workout has any.
              totalVolume: Math.max(existing.totalVolume, s.totalVolume),
              // An omitted mark is no change; only an explicit null is an Undo.
              ...(newer
                ? { ...(s.deletedAtMs !== undefined ? { deletedAtMs: s.deletedAtMs } : {}), revisionMs: s.revisionMs }
                : {}),
              heartRateSummaryJson: existing.heartRateSummaryJson ?? s.heartRateSummaryJson ?? null,
              checkInJson: mergedCheckIn(existing.checkInJson, s.checkInJson),
            },
          });
          acceptedCounts.sessions += 1;
        }
        volumeSessions.add(s.id);
      }

      // 5. SetLogs: new ones are inserted (idempotent on UUID). An existing one takes an edit-aware
      // peer's weight, reps, volume and deletion mark when its revision is newer; an older peer's
      // push changes nothing but a missing lifter. Touched workouts get their volume recomputed.
      // A set's lighter-reps columns aren't edited; an older peer's edit gets the stored lighter-reps
      // volume added back (setVolume.ts), so a peer that doesn't know the columns can't drop it.
      // A lifter is stored only if the server has that profile (soft-deleted ones count, so old
      // attribution stays valid). An unknown one is stored as none: reads fall back to the session
      // owner, and since a stored lifter is final, a later push naming a known profile can still fill it.
      const knownLifters = new Map<string, boolean>();
      const knownLifter = async (id: string | null | undefined): Promise<string | null> => {
        if (!id) return null;
        let known = knownLifters.get(id);
        if (known === undefined) {
          known = (await tx.user.findUnique({ where: { id }, select: { id: true } })) != null;
          knownLifters.set(id, known);
        }
        return known ? id : null;
      };
      for (const log of bundle.setLogs) {
        const editAware = log.revisionMs != null;
        const exists = await tx.setLog.findUnique({
          where: { id: log.id },
          select: {
            id: true,
            userId: true,
            sessionId: true,
            revisionMs: true,
            timestamp: true,
            assistedReps: true,
            assistedVolumeLb: true,
            timingJson: true,
            repsJson: true,
            rpe: true,
            trace: { select: { setLogId: true } },
          },
        });
        if (exists) {
          const edited =
            editAware && exists.sessionId === log.sessionId && isNewerRevision(log.revisionMs, setRevisionMs(exists));
          if (edited) {
            await tx.setLog.update({
              where: { id: log.id },
              data: {
                weightLb: log.weightLb,
                repsCompleted: log.repsCompleted,
                // A push that carries a lighter-reps volume counted it already. One without it (an
                // older peer) counted full reps only: add the stored lighter reps back.
                volumeLb:
                  exists.assistedVolumeLb == null || log.assistedVolumeLb != null
                    ? log.volumeLb
                    : setVolumeLb(log.weightLb, log.repsCompleted, exists.assistedReps, exists.assistedVolumeLb),
                ...(log.deletedAtMs !== undefined ? { deletedAtMs: log.deletedAtMs } : {}),
                revisionMs: log.revisionMs,
              },
            });
            volumeSessions.add(log.sessionId);
            acceptedCounts.setLogs += 1;
          }
          // Sets are append-only, except a lifter the server never stored (e.g. the set came
          // through a server without the column): fill it in, never replace a stored one, and only
          // from a push that describes the same set (same session).
          const lifter = exists.userId == null && exists.sessionId === log.sessionId
            ? await knownLifter(log.userId)
            : null;
          if (lifter) {
            await tx.setLog.updateMany({
              where: { id: log.id, userId: null, sessionId: log.sessionId },
              data: { userId: lifter },
            });
          }
          // Its timing and reps too: a set that came through a server without the columns has none. And how hard
          // it felt, which a lifter tells after the set was logged.
          if (exists.sessionId === log.sessionId) {
            const timingJson = exists.timingJson == null ? storedSetTiming(log.timingJson) : null;
            const repsJson = exists.repsJson == null ? storedSetReps(log.repsJson) : null;
            const rpe = toldRpe(exists.rpe) === null ? toldRpe(log.rpe) : null;
            if (timingJson || repsJson || rpe !== null) {
              await tx.setLog.update({
                where: { id: log.id },
                data: { ...(timingJson ? { timingJson } : {}), ...(repsJson ? { repsJson } : {}), ...(rpe !== null ? { rpe } : {}) },
              });
              // Counted once, so connected kiosks are told of it: not again with an edit taken above
              if (!edited) acceptedCounts.setLogs += 1;
            }
            const trace = exists.trace ? null : storedSetTrace(log.traceJson);
            if (trace) await tx.setTrace.create({ data: { setLogId: log.id, json: trace } });
          }
          continue;
        }
        const mappedExId = exerciseIdRemap[log.exerciseId] ?? log.exerciseId;
        const sessionExists = await tx.workoutSession.findUnique({
          where: { id: log.sessionId },
          select: { id: true },
        });
        if (!sessionExists) continue;
        if (isRestore) {
          const exExists = await tx.exercise.findUnique({ where: { id: mappedExId }, select: { id: true } });
          if (!exExists) continue;
        }
        await tx.setLog.create({
          data: {
            id: log.id,
            sessionId: log.sessionId,
            exerciseId: mappedExId,
            setNumber: log.setNumber,
            mode: log.mode,
            modifierPct: log.modifierPct,
            weightLb: log.weightLb,
            repsCompleted: log.repsCompleted,
            volumeLb: log.volumeLb,
            ...syncedAssistedColumns(log),
            timingJson: storedSetTiming(log.timingJson),
            repsJson: storedSetReps(log.repsJson),
            rpe: toldRpe(log.rpe),
            ...setPlanColumns(log),
            timestamp: toSafeDate(null, log.timestamp),
            userId: await knownLifter(log.userId),
            deletedAtMs: editAware ? (log.deletedAtMs ?? null) : null,
            revisionMs: editAware ? log.revisionMs : null,
          },
        });
        const trace = storedSetTrace(log.traceJson);
        if (trace) await tx.setTrace.create({ data: { setLogId: log.id, json: trace } });
        volumeSessions.add(log.sessionId);
        acceptedCounts.setLogs += 1;
      }
      // A workout's volume is the sum of its live sets, so neither a stale pushed total (MAX
      // above) nor a deleted set's volume survives. A workout with no set rows here keeps its total.
      for (const sid of volumeSessions) {
        await recomputeSessionVolume(tx, sid);
      }
      // Each (lifter, exercise) in those workouts has its stored record checked after step 6.
      const recordPairs = new Map<string, readonly [string, string]>();
      const addRecordPair = (userId: string, exerciseId: string) =>
        recordPairs.set(JSON.stringify([userId, exerciseId]), [userId, exerciseId]);
      const touched = Array.from(volumeSessions);
      for (let i = 0; i < touched.length; i += 500) {
        const rows = await tx.setLog.findMany({
          where: { sessionId: { in: touched.slice(i, i + 500) } },
          select: { userId: true, exerciseId: true, session: { select: { userId: true } } },
        });
        for (const r of rows) addRecordPair(r.userId ?? r.session.userId, r.exerciseId);
      }

      // 6. PersonalRecords (max envelope). A PR with no estimated 1RM came from a set with
      // no completed reps: skip that row (not the whole push, so its sessions and set logs
      // still land) so an unpatched peer can't sync a 0-rep "record" back in.
      for (const pr of bundle.personalRecords) {
        if (!(pr.oneRepMaxEst > 0)) continue;
        const mappedExId = exerciseIdRemap[pr.exerciseId] ?? pr.exerciseId;
        const existing = await tx.personalRecord.findUnique({
          where: {
            userId_exerciseId: {
              userId: pr.userId,
              exerciseId: mappedExId,
            },
          },
        });
        if (!existing) {
          if (isRestore) {
            const [ownerExists, exExists] = await Promise.all([
              tx.user.findUnique({ where: { id: pr.userId }, select: { id: true } }),
              tx.exercise.findUnique({ where: { id: mappedExId }, select: { id: true } }),
            ]);
            if (!ownerExists || !exExists) continue;
          }
          const idTaken = await tx.personalRecord.findUnique({ where: { id: pr.id }, select: { id: true } });
          await tx.personalRecord.create({
            data: {
              id: idTaken ? randomUUID() : pr.id,
              userId: pr.userId,
              exerciseId: mappedExId,
              oneRepMaxEst: pr.oneRepMaxEst,
              maxWeightLb: pr.maxWeightLb,
            },
          });
        } else {
          await tx.personalRecord.update({
            where: { id: existing.id },
            data: {
              oneRepMaxEst: Math.max(existing.oneRepMaxEst, pr.oneRepMaxEst),
              maxWeightLb: Math.max(existing.maxWeightLb, pr.maxWeightLb),
            },
          });
        }
        acceptedCounts.personalRecords += 1;
        addRecordPair(pr.userId, mappedExId);
      }
      // A stored record whose counted sets are all deleted now (this push's deletions, or a record
      // pushed by a device that still holds it) is removed, as the kiosk removes its own, so it
      // stops showing and travelling. One with live sets is raised to them (put back if a workout
      // came back), never lowered.
      await reconcileStoredRecords(tx, recordPairs.values());

      // 7. Friends (LWW on unique [userId, pubkeyHex])
      for (const fr of bundle.friends) {
        const existing = await tx.friend.findUnique({
          where: {
            userId_pubkeyHex: {
              userId: fr.userId,
              pubkeyHex: fr.pubkeyHex,
            },
          },
        });
        const deletedAt = fr.deletedAtMs ? new Date(fr.deletedAtMs) : null;
        if (!existing) {
          if (isRestore) {
            const ownerExists = await tx.user.findUnique({ where: { id: fr.userId }, select: { id: true } });
            if (!ownerExists) continue;
          }
          const idTaken = await tx.friend.findUnique({ where: { id: fr.id }, select: { id: true } });
          await tx.friend.create({
            data: {
              ...restoreUpdatedAt(fr.updatedAtMs),
              id: idTaken ? randomUUID() : fr.id,
              userId: fr.userId,
              npub: fr.npub,
              pubkeyHex: fr.pubkeyHex,
              displayName: fr.displayName,
              avatarUrl: fr.avatarUrl ?? null,
              relaysJson: fr.relaysJson ?? null,
              lastSeenAt: fr.lastSeenAt ? toSafeDate(null, fr.lastSeenAt) : null,
              createdAt: toSafeDate(null, fr.createdAt),
              deletedAt,
            },
          });
          acceptedCounts.friends += 1;
        } else if (fr.updatedAtMs >= existing.updatedAt.getTime()) {
          await tx.friend.update({
            where: { id: existing.id },
            data: {
              ...restoreUpdatedAt(fr.updatedAtMs),
              npub: fr.npub,
              displayName: fr.displayName,
              avatarUrl: fr.avatarUrl ?? null,
              relaysJson: fr.relaysJson ?? null,
              lastSeenAt: fr.lastSeenAt ? toSafeDate(null, fr.lastSeenAt) : existing.lastSeenAt,
              deletedAt,
            },
          });
          acceptedCounts.friends += 1;
        }
      }

      // 8. A lifter this push deleted (or deleted earlier) takes their live routines and friends
      // along, even when the pushing device still had them live.
      sweptTemplates = (await sweepOrphanedLifterRows(tx)).templates;
    },
    { timeout: 120_000, maxWait: 30_000 }
  );

  // A pushed deletion of the workout this server advertises as active ends it here too, without a
  // completion event (a kiosk never deletes its own workout in progress, so this one is another
  // client's, deleted from a kiosk's History).
  const activeSessionId = sessionCoordinator.getState().activeSessionId;
  if (
    activeSessionId &&
    options.disableResistance &&
    bundle.sessions.some((s) => s.id === activeSessionId && s.deletedAtMs != null)
  ) {
    const active = await prisma.workoutSession.findUnique({
      where: { id: activeSessionId },
      select: { deletedAtMs: true },
    });
    if (active?.deletedAtMs != null) endDeletedActiveSession(activeSessionId, options.disableResistance);
  }

  if (isRestore) {
    for (const uid of deletedUserIds) {
      sessionCoordinator.removeWorkInParticipant(uid);
    }
    await sessionCoordinator.selectFallbackIfMissing(prisma);
  }

  const anyRestored = programsChanged || acceptedCounts.programShelves + acceptedCounts.users +
    acceptedCounts.exercises + acceptedCounts.templates + acceptedCounts.sessions +
    acceptedCounts.setLogs + acceptedCounts.personalRecords + acceptedCounts.friends > 0;
  const notifyRestored = () => {
    if (acceptedCounts.users > 0) options.broadcastToClients?.({ type: 'users_updated' });
    for (const [userId, screenPrefs] of screenPrefsStored) {
      options.broadcastToClients?.({ type: 'screen_prefs_updated', userId, screenPrefs });
    }
    if (acceptedCounts.exercises > 0) options.broadcastToClients?.({ type: 'exercises_updated' });
    if (acceptedCounts.templates + sweptTemplates > 0 || programsChanged) options.broadcastToClients?.({ type: 'templates_updated' });
    if (anyRestored) options.notifyTonalSyncPoke?.(bundle.deviceId);
  };

  if (isRestore) {
    try {
      commitRestoreRuntimeSettings(pendingDemoPip, anyRestored ? Date.now() : null);
    } finally {
      notifyRestored();
    }
  } else {
    notifyRestored();
  }

  return {
    exerciseIdRemap,
    acceptedCounts,
    rejectedPrograms,
    conflictingPrograms,
    rejectedTemplates,
  };
}

export async function buildPullPayload(
  sinceMs: number,
  includeParentTombstones: boolean,
  supportsProgramTargets = true,
  portableBackup = false,
  includeReferencedSeedUsers = false
) {
  // If a restore ran at or after the client's sync cursor, restored rows may carry older source
  // updatedAt timestamps: widen this pull to a full snapshot so the client receives them.
  const crossedRestore = sinceMs > 0 && sinceMs <= getLastRestoreAtMs();
  const effectiveSinceMs = crossedRestore ? 0 : sinceMs;
  const sinceDate = effectiveSinceMs > 0 ? new Date(effectiveSinceMs) : null;
  const serverTimeMs = Date.now();
  // Always include parent tombstones on full pulls/restore bundles so foreign-key integrity
  // never breaks when historical sessions/logs reference soft-deleted users, exercises, or routines.
  const includeDeleted = includeParentTombstones || effectiveSinceMs === 0;

  const [[programShelves, programs, programDeletions, users, exercises, templates, sessions, setLogs, prs, friends], pendingQueuedWorkout] =
    await Promise.all([
      prisma.$transaction([
        prisma.programShelf.findMany({ where: sinceDate ? { receivedAt: { gte: sinceDate } } : {} }),
        prisma.trainingProgram.findMany({
          include: withDays,
          where: sinceDate ? { receivedAt: { gte: sinceDate } } : {},
        }),
        prisma.programDeletion.findMany({ where: sinceDate ? { receivedAt: { gte: sinceDate } } : {} }),
        prisma.user.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            // A layout-only write keeps updatedAt (see the push and the screen-prefs PATCH), so
            // screenPrefsChangedAt brings it into delta pulls.
            ...(sinceDate
              ? { OR: [{ updatedAt: { gte: sinceDate } }, { screenPrefsChangedAt: { gte: sinceDate } }] }
              : {}),
          },
          orderBy: { createdAt: 'asc' },
        }),
        prisma.exercise.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            // Catalog reconcile writes keep last-writer-wins stamps (often far in the past), so
            // catalogAppliedAt brings them into delta pulls.
            ...(sinceDate
              ? { OR: [{ updatedAt: { gte: sinceDate } }, { catalogAppliedAt: { gte: sinceDate } }] }
              : {}),
          },
          orderBy: { name: 'asc' },
        }),
        prisma.workoutTemplate.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            ...(sinceDate ? { updatedAt: { gte: sinceDate } } : {}),
          },
          orderBy: { createdAt: 'desc' },
        }),
        prisma.workoutSession.findMany({
          where: sinceDate ? { updatedAt: { gte: sinceDate } } : undefined,
          orderBy: { startedAt: 'desc' },
        }),
        prisma.setLog.findMany({
          where: sinceDate ? { updatedAt: { gte: sinceDate } } : undefined,
          orderBy: { timestamp: 'asc' },
        }),
        // Never hand out a PR with no estimated 1RM (a 0-rep set's leftover), on pull or restore.
        prisma.personalRecord.findMany({
          where: {
            oneRepMaxEst: { gt: 0 },
            ...(sinceDate ? { updatedAt: { gte: sinceDate } } : {}),
          },
        }),
        prisma.friend.findMany({
          where: {
            ...(includeDeleted ? {} : { deletedAt: null }),
            ...(sinceDate ? { updatedAt: { gte: sinceDate } } : {}),
          },
        }),
      ]),
      getPendingQueuedWorkout(),
    ]);
  // A profile created from a set push or epoch-0 demo seed can have updatedAt older than this
  // cursor: include every profile referenced by pulled sets, templates, or sessions so foreign
  // keys on the tablet always resolve cleanly on incremental pulls.
  const pulledUserIds = new Set(users.map((u) => u.id));
  const missingLifterIds = [
    ...new Set(
      [
        ...setLogs.map((l) => l.userId),
        ...templates.map((t) => t.userId),
        ...programShelves.map((p) => p.userId),
        ...programs.map((p) => p.userId),
        ...sessions.map((s) => s.userId),
      ].filter((id): id is string => !!id && !pulledUserIds.has(id))
    ),
  ];
  const lifterUsers = missingLifterIds.length > 0
    ? await prisma.user.findMany({ where: { id: { in: missingLifterIds } } })
    : [];
  const referencedSeedUserIds = includeReferencedSeedUsers
    ? new Set<string>([
        ...programShelves.map((p) => p.userId),
        ...programs.map((p) => p.userId),
        ...templates.map((t) => t.userId),
        ...sessions.map((s) => s.userId),
        ...setLogs.map((l) => l.userId).filter((id): id is string => Boolean(id)),
        ...prs.map((p) => p.userId),
        ...friends.map((f) => f.userId),
      ])
    : null;

  return {
    syncProtocolVersion: SYNC_PROTOCOL_VERSION,
    serverTimeMs,
    // This server keeps each profile's Workout Screen layout (screenPrefs + screenPrefsUpdatedAtMs). An older
    // one leaves this out and drops the field from pushes, so a kiosk sends its layouts again once it sees it.
    screenPrefsSync: true,
    users: [...users, ...lifterUsers]
      // A starter profile with a stored layout goes too: the layout is set without touching the profile.
      .filter((u) => !isUntouchedDemoSeedUser(u.id, u.updatedAt.getTime()) || u.screenPrefsJson != null ||
        !!referencedSeedUserIds?.has(u.id))
      .map((u) => ({
      id: u.id,
      name: u.name,
      avatarColor: u.avatarColor,
      preferredMusicProvider: u.preferredMusicProvider,
      themeMode: u.themeMode,
      accentColor: u.accentColor,
      weightUnit: u.weightUnit,
      weekStart: u.weekStart,
      screenPrefs: readStoredScreenPrefs(u.screenPrefsJson),
      screenPrefsUpdatedAtMs: u.screenPrefsJson ? (toScreenPrefsRevision(u.screenPrefsUpdatedAtMs) ?? 0) : null,
      nostrPubKeyHex: u.nostrPubKeyHex,
      nostrNpub: u.nostrNpub,
      nostrRelays: u.nostrRelays,
      shareWorkouts: u.shareWorkouts,
      demoPipEnabled: getDemoPipEnabled(u.id),
      createdAt: u.createdAt.toISOString(),
      updatedAt: u.updatedAt.toISOString(),
      updatedAtMs: u.updatedAt.getTime(),
      deletedAtMs: u.deletedAt ? u.deletedAt.getTime() : null,
    })),
    exercises: exercises.map((e) => ({
      id: e.id,
      name: e.name,
      muscleGroup: e.muscleGroup,
      accessory: e.accessory,
      recommendedHeight: e.recommendedHeight,
      recommendedRotation: e.recommendedRotation,
      recommendedAngle: e.recommendedAngle,
      allowedHeights: parsePositionSet(e.allowedHeights),
      allowedRotations: parsePositionSet(e.allowedRotations),
      allowedAngles: parsePositionSet(e.allowedAngles),
      unilateral: e.unilateral,
      notes: e.notes,
      mediaUrl: e.mediaUrl,
      // Stored values: null = no value yet (the receiver keeps its own, or leaves a new row unset).
      muscleGroups: parseMuscleGroups(e.muscleGroups).length > 0 ? parseMuscleGroups(e.muscleGroups) : null,
      place: e.place,
      sides: e.sides,
      tracking: e.tracking,
      catalogKey: e.catalogKey,
      catalogRev: e.catalogRev,
      catalogHash: e.catalogHash,
      updatedAtMs: e.updatedAt.getTime(),
      deletedAtMs: e.deletedAt ? e.deletedAt.getTime() : null,
    })),
    programShelves: programShelves.map(unpackShelf),
    programs: programs.map(unpackProgram),
    programDeletions: programDeletions.map(({ id, userId, deletedAtMs }) => ({ id, userId, deletedAtMs })),
    templates: templates.map((t) => {
      const incompatible = !supportsProgramTargets && requiresProgramTargetsJson(t.blocksJson);
      // Legacy sync needs a tombstone. Portable backups retain native targets separately.
      return {
        id: t.id,
        userId: t.userId,
        name: t.name,
        description: t.description,
        blocksJson: incompatible ? '[]' : t.blocksJson,
        ...(portableBackup && incompatible ? { nativeBlocksJson: t.blocksJson } : {}),
        scheduleDays: parseScheduleDays(t.scheduleDays),
        createdAt: t.createdAt.toISOString(),
        updatedAt: t.updatedAt.toISOString(),
        updatedAtMs: t.updatedAt.getTime(),
        deletedAtMs: incompatible && !portableBackup ? t.updatedAt.getTime() : t.deletedAt ? t.deletedAt.getTime() : null,
        archivedAtMs: t.archivedAt ? t.archivedAt.getTime() : null,
      };
    }),
    sessions: sessions.map((s) => ({
      id: s.id,
      userId: s.userId,
      templateId: s.templateId,
      startedAt: s.startedAt.toISOString(),
      completedAt: s.completedAt ? s.completedAt.toISOString() : null,
      totalVolume: s.totalVolume,
      updatedAtMs: Math.max(s.updatedAt.getTime(), (s.completedAt ?? s.startedAt).getTime()),
      deletedAtMs: s.deletedAtMs == null ? null : wireMs(s.deletedAtMs),
      revisionMs: wireMs(sessionRevisionMs(s)),
      programClocks: JSON.parse(s.programClocks ?? "null"),
      heartRateSummaryJson: s.heartRateSummaryJson ?? null,
      checkInJson: s.checkInJson ?? null,
    })),
    setLogs: setLogs.map((l) => ({
      id: l.id,
      sessionId: l.sessionId,
      exerciseId: l.exerciseId,
      setNumber: l.setNumber,
      mode: l.mode,
      modifierPct: l.modifierPct,
      weightLb: l.weightLb,
      repsCompleted: l.repsCompleted,
      volumeLb: l.volumeLb,
      rpe: l.rpe,
      assistedReps: l.assistedReps,
      assistedVolumeLb: l.assistedVolumeLb,
      timingJson: l.timingJson,
      repsJson: l.repsJson,
      targetReps: l.targetReps,
      targetWeightLb: l.targetWeightLb,
      blockIndex: l.blockIndex,
      stepIndex: l.stepIndex,
      side: l.side,
      timestamp: l.timestamp.toISOString(),
      updatedAtMs: Math.max(l.updatedAt.getTime(), l.timestamp.getTime()),
      userId: l.userId,
      deletedAtMs: l.deletedAtMs == null ? null : wireMs(l.deletedAtMs),
      revisionMs: wireMs(setRevisionMs(l)),
    })),
    personalRecords: prs.map((p) => ({
      id: p.id,
      userId: p.userId,
      exerciseId: p.exerciseId,
      oneRepMaxEst: p.oneRepMaxEst,
      maxWeightLb: p.maxWeightLb,
      updatedAt: p.updatedAt.toISOString(),
      updatedAtMs: p.updatedAt.getTime(),
    })),
    friends: friends.map((f) => ({
      id: f.id,
      userId: f.userId,
      npub: f.npub,
      pubkeyHex: f.pubkeyHex,
      displayName: f.displayName,
      avatarUrl: f.avatarUrl,
      relaysJson: f.relaysJson,
      lastSeenAt: f.lastSeenAt ? f.lastSeenAt.toISOString() : null,
      createdAt: f.createdAt.toISOString(),
      updatedAt: f.updatedAt.toISOString(),
      updatedAtMs: f.updatedAt.getTime(),
      deletedAtMs: f.deletedAt ? f.deletedAt.getTime() : null,
    })),
    pendingQueuedWorkout: supportsProgramTargets || !requiresProgramTargets(pendingQueuedWorkout?.blocks)
      ? pendingQueuedWorkout : null,
  };
}

export async function buildRestoreBundle(supportsProgramTargets = true, portableBackup = true) {
  const bundle = await buildPullPayload(0, true, supportsProgramTargets, portableBackup, true);
  return {
    version: 1,
    exportedAt: new Date().toISOString(),
    ...bundle,
  };
}

export function createSyncRouter(deps: SyncRouterDeps): Router {
  const router = Router();
  // Restoring an older database requires restarting the server, even at the same URL.
  const programClocksEpoch = randomUUID();

  router.get('/program-catalog', (_req, res) => { res.json(programIds()); });
  const notifyCatalogExercises = () => deps.broadcastToClients({ type: 'exercises_updated' });
  router.post('/program-catalog', (req, res) => receiveCatalog(req, res, notifyCatalogExercises));
  router.post('/program-catalog/export', exportCatalog);

  router.get('/status', async (_req, res, next) => {
    try {
      const pending = await getPendingQueuedWorkout();
      res.json({
        ok: true,
        syncProtocolVersion: SYNC_PROTOCOL_VERSION,
        serverTimeMs: Date.now(),
        tonalSyncConnected: deps.isTonalSyncConnected?.() ?? false,
        hasPendingQueuedWorkout: pending !== null,
      });
    } catch (err) {
      next(err);
    }
  });

  router.post('/push', async (req, res, next) => {
    try {
      const expectedEpoch = req.get('X-Swonal-Program-Epoch');
      const { exerciseIdRemap, acceptedCounts, rejectedTemplates, rejectedPrograms, conflictingPrograms } = await applySyncBundle(req.body, {
        mode: 'sync',
        staleProgramEpoch: expectedEpoch !== undefined && expectedEpoch !== programClocksEpoch,
        supportsProgramTargets: req.get('X-Swonal-Program-Targets') === '1',
        broadcastToClients: deps.broadcastToClients,
        notifyTonalSyncPoke: deps.notifyTonalSyncPoke,
        disableResistance: deps.disableResistance,
      });

      res.json({
        ok: true,
        syncProtocolVersion: SYNC_PROTOCOL_VERSION,
        serverTimeMs: Date.now(),
        exerciseIdRemap,
        // Older kiosks acknowledge every program when the collection key is present.
        acceptedCounts: rejectedPrograms.length ? { ...acceptedCounts, programs: undefined } : acceptedCounts,
        rejectedPrograms,
        conflictingPrograms,
        rejectedTemplates,
        // Tells an edit-aware kiosk that this server stores edits and deletion marks (PR 14b).
        historyEditSync: true,
        programClocksSync: true,
        programClocksEpoch,
      });
    } catch (err) {
      await recordKioskPushFailed(req.headers, err);
      next(err);
    }
  });

  router.get('/pull', async (req, res, next) => {
    try {
      const sinceRaw = typeof req.query.since === 'string' ? Number(req.query.since) : 0;
      const sinceMs = Number.isFinite(sinceRaw) && sinceRaw > 0 ? sinceRaw : 0;
      const arrivedAt = new Date();
      await recoverCatalogForSync(notifyCatalogExercises);
      const payload = await buildPullPayload(sinceMs, sinceMs > 0, req.get('X-Swonal-Program-Targets') === '1');
      // The kiosk pulls only after its pushes were accepted, so its data was all here on arrival.
      await recordKioskSynced(arrivedAt);
      res.json({ ...payload, programCatalogSha256: programCatalogFingerprint() });
    } catch (err) {
      next(err);
    }
  });

  router.post('/ack-queued-workout', async (req, res, next) => {
    try {
      const body = req.body as { queuedAt?: unknown } | undefined;
      const queuedAt = typeof body?.queuedAt === 'string' ? body.queuedAt : undefined;
      await clearPendingQueuedWorkout(queuedAt);
      res.json({ ok: true });
    } catch (err) {
      next(err);
    }
  });

  const handleRestoreBundle = async (req: Request, res: { json: (v: unknown) => void }, next: (e: unknown) => void) => {
    try {
      res.json(await buildRestoreBundle(req.get('X-Swonal-Program-Targets') === '1', req.method === 'GET'));
    } catch (err) {
      next(err);
    }
  };
  router.get('/restore-bundle', handleRestoreBundle);
  router.post('/restore-bundle', handleRestoreBundle);

  return router;
}
