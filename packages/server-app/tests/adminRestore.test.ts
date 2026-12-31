import crypto from 'crypto';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { getDemoPipEnabled, invalidateRuntimeSettingsCache, setDemoPipEnabled } from '../src/server/services/runtimeSettings';

const RUN_ID = `ar-${crypto.randomUUID().slice(0, 8)}`;

async function buildAndroidKioskSqliteBuffer(opts: { legacySchema?: boolean } = {}): Promise<{
  buffer: Buffer;
  ids: {
    userId: string;
    exerciseId: string;
    templateId: string;
    sessionId: string;
    preparedSessionId: string;
    setLogId: string;
    inferredSetLogId: string;
    prId: string;
    friendId: string;
    deletedProgramId: string;
  };
}> {
  const suffix = `${RUN_ID}-${opts.legacySchema ? 'legacy' : 'full'}`;
  const ids = {
    userId: `apk-user-${suffix}`,
    exerciseId: `apk-ex-${suffix}`,
    templateId: `apk-tpl-${suffix}`,
    sessionId: `apk-sess-${suffix}`,
    preparedSessionId: `apk-prep-${suffix}`,
    setLogId: `apk-set-${suffix}`,
    inferredSetLogId: `apk-set-inf-${suffix}`,
    prId: `apk-pr-${suffix}`,
    friendId: `apk-friend-${suffix}`,
    deletedProgramId: crypto.randomUUID(),
  };

  const tmpPath = path.join(os.tmpdir(), `swonal-apk-fixture-${crypto.randomUUID()}.db`);
  const client = new PrismaClient({ datasources: { db: { url: `file:${tmpPath}` } } });
  const nowMs = Date.now();
  const nowIso = new Date(nowMs).toISOString();

  try {
    if (opts.legacySchema) {
      await client.$executeRawUnsafe(`
        CREATE TABLE users (
          id TEXT PRIMARY KEY,
          name TEXT NOT NULL,
          avatar_color TEXT NOT NULL DEFAULT '#3B82F6',
          preferred_music_provider TEXT NOT NULL DEFAULT 'spotify',
          theme_mode TEXT NOT NULL DEFAULT 'dark',
          accent_color TEXT NOT NULL DEFAULT '#00F0FF',
          weight_unit TEXT NOT NULL DEFAULT 'LB',
          nostr_pub_key_hex TEXT,
          nostr_npub TEXT,
          nostr_relays_json TEXT,
          share_workouts INTEGER NOT NULL DEFAULT 1,
          demo_pip_enabled INTEGER NOT NULL DEFAULT 1,
          created_at TEXT NOT NULL,
          updated_at TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE exercises (
          id TEXT PRIMARY KEY,
          name TEXT NOT NULL UNIQUE,
          muscle_group TEXT NOT NULL,
          accessory TEXT NOT NULL DEFAULT 'HANDLES',
          recommended_height INTEGER NOT NULL DEFAULT 4,
          recommended_rotation INTEGER NOT NULL DEFAULT 2,
          recommended_angle INTEGER NOT NULL DEFAULT 1,
          unilateral INTEGER NOT NULL DEFAULT 0,
          notes TEXT,
          media_url TEXT,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE workout_templates (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL,
          name TEXT NOT NULL,
          description TEXT,
          blocks_json TEXT NOT NULL,
          schedule_days_json TEXT,
          created_at TEXT NOT NULL,
          updated_at TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE workout_sessions (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL,
          template_id TEXT,
          started_at TEXT NOT NULL,
          completed_at TEXT,
          total_volume REAL NOT NULL DEFAULT 0.0,
          updated_at_ms INTEGER NOT NULL
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE set_logs (
          id TEXT PRIMARY KEY,
          session_id TEXT NOT NULL,
          exercise_id TEXT NOT NULL,
          set_number INTEGER NOT NULL,
          mode TEXT NOT NULL DEFAULT 'standard',
          modifier_pct INTEGER NOT NULL DEFAULT 0,
          weight_lb REAL NOT NULL,
          reps_completed INTEGER NOT NULL,
          volume_lb REAL NOT NULL,
          rpe REAL,
          timestamp TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL
        );
      `);
    } else {
      await client.$executeRawUnsafe(`
        CREATE TABLE users (
          id TEXT PRIMARY KEY,
          name TEXT NOT NULL,
          avatar_color TEXT NOT NULL DEFAULT '#3B82F6',
          preferred_music_provider TEXT NOT NULL DEFAULT 'spotify',
          theme_mode TEXT NOT NULL DEFAULT 'dark',
          accent_color TEXT NOT NULL DEFAULT '#00F0FF',
          weight_unit TEXT NOT NULL DEFAULT 'LB',
          nostr_priv_key_enc TEXT,
          nostr_pub_key_hex TEXT,
          nostr_npub TEXT,
          nostr_relays_json TEXT,
          share_workouts INTEGER NOT NULL DEFAULT 1,
          demo_pip_enabled INTEGER NOT NULL DEFAULT 1,
          created_at TEXT NOT NULL,
          updated_at TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER,
          dirty_sync INTEGER NOT NULL DEFAULT 0,
          week_start INTEGER,
          screen_prefs_json TEXT,
          screen_prefs_updated_at_ms INTEGER
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE exercises (
          id TEXT PRIMARY KEY,
          name TEXT NOT NULL UNIQUE,
          muscle_group TEXT NOT NULL,
          accessory TEXT NOT NULL DEFAULT 'HANDLES',
          recommended_height INTEGER NOT NULL DEFAULT 4,
          recommended_rotation INTEGER NOT NULL DEFAULT 2,
          recommended_angle INTEGER NOT NULL DEFAULT 1,
          unilateral INTEGER NOT NULL DEFAULT 0,
          notes TEXT,
          media_url TEXT,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER,
          dirty_sync INTEGER NOT NULL DEFAULT 0,
          allowed_heights TEXT NOT NULL DEFAULT '',
          allowed_rotations TEXT NOT NULL DEFAULT '',
          allowed_angles TEXT NOT NULL DEFAULT '',
          catalog_key TEXT,
          catalog_rev INTEGER,
          catalog_hash TEXT,
          muscle_groups TEXT,
          place TEXT,
          sides TEXT,
          tracking TEXT
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE workout_templates (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL,
          name TEXT NOT NULL,
          description TEXT,
          blocks_json TEXT NOT NULL,
          schedule_days_json TEXT,
          created_at TEXT NOT NULL,
          updated_at TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER,
          dirty_sync INTEGER NOT NULL DEFAULT 0,
          archived_at_ms INTEGER
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE workout_sessions (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL,
          template_id TEXT,
          started_at TEXT NOT NULL,
          completed_at TEXT,
          total_volume REAL NOT NULL DEFAULT 0.0,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER,
          dirty_sync INTEGER NOT NULL DEFAULT 0,
          prepared INTEGER NOT NULL DEFAULT 0,
          heart_rate_summary_json TEXT
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE set_logs (
          id TEXT PRIMARY KEY,
          session_id TEXT NOT NULL,
          exercise_id TEXT NOT NULL,
          set_number INTEGER NOT NULL,
          mode TEXT NOT NULL DEFAULT 'standard',
          modifier_pct INTEGER NOT NULL DEFAULT 0,
          weight_lb REAL NOT NULL,
          reps_completed INTEGER NOT NULL,
          volume_lb REAL NOT NULL,
          rpe REAL,
          timestamp TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          dirty_sync INTEGER NOT NULL DEFAULT 0,
          target_reps INTEGER,
          target_weight_lb REAL,
          block_index INTEGER,
          step_index INTEGER,
          side INTEGER,
          user_id TEXT,
          user_id_inferred INTEGER NOT NULL DEFAULT 0,
          deleted_at_ms INTEGER,
          assisted_reps INTEGER,
          assisted_volume_lb REAL
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE personal_records (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL,
          exercise_id TEXT NOT NULL,
          one_rep_max_est REAL NOT NULL,
          max_weight_lb REAL NOT NULL,
          updated_at TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          dirty_sync INTEGER NOT NULL DEFAULT 0
        );
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE friends (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL,
          npub TEXT NOT NULL,
          pubkey_hex TEXT NOT NULL,
          display_name TEXT NOT NULL,
          avatar_url TEXT,
          relays_json TEXT,
          last_seen_at TEXT,
          created_at TEXT NOT NULL,
          updated_at TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          deleted_at_ms INTEGER,
          dirty_sync INTEGER NOT NULL DEFAULT 0
        );
      `);
      // Extra APK-only tables that must be ignored cleanly on import
      await client.$executeRawUnsafe(`
        CREATE TABLE music_integrations (id TEXT PRIMARY KEY, user_id TEXT NOT NULL, provider TEXT NOT NULL);
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE friend_activities (id TEXT PRIMARY KEY, event_id TEXT NOT NULL);
      `);
      await client.$executeRawUnsafe(`
        CREATE TABLE pr_events (id TEXT PRIMARY KEY, set_log_id TEXT NOT NULL);
      `);
    }

    // Insert fixture rows
    if (opts.legacySchema) {
      await client.$executeRawUnsafe(
        `INSERT INTO users (id, name, weight_unit, created_at, updated_at, updated_at_ms) VALUES (?, ?, 'KG', ?, ?, ?)`,
        ids.userId,
        'Legacy Kiosk Lifter',
        nowIso,
        nowIso,
        nowMs
      );
      await client.$executeRawUnsafe(
        `INSERT INTO exercises (id, name, muscle_group, accessory, updated_at_ms) VALUES (?, ?, 'Back', 'HANDLES', ?)`,
        ids.exerciseId,
        `Legacy APK Row ${suffix}`,
        nowMs
      );
      const blocksJson = JSON.stringify([
        {
          id: 'blk-1',
          type: 'STRAIGHT_SET',
          rounds: 1,
          restBetweenSetsSec: 60,
          restAfterBlockSec: 90,
          items: [{ exerciseId: ids.exerciseId, targetSets: 1, targetReps: 8, targetWeightLb: 60 }],
        },
      ]);
      await client.$executeRawUnsafe(
        `INSERT INTO workout_templates (id, user_id, name, blocks_json, schedule_days_json, created_at, updated_at, updated_at_ms) VALUES (?, ?, ?, ?, '[1,3,5]', ?, ?, ?)`,
        ids.templateId,
        ids.userId,
        `Legacy Routine ${suffix}`,
        blocksJson,
        nowIso,
        nowIso,
        nowMs
      );
      await client.$executeRawUnsafe(
        `INSERT INTO workout_sessions (id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms) VALUES (?, ?, ?, ?, ?, 480, ?)`,
        ids.sessionId,
        ids.userId,
        ids.templateId,
        nowIso,
        nowIso,
        nowMs
      );
      await client.$executeRawUnsafe(
        `INSERT INTO set_logs (id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms) VALUES (?, ?, ?, 1, 'standard', 0, 60, 8, 480, ?, ?)`,
        ids.setLogId,
        ids.sessionId,
        ids.exerciseId,
        nowIso,
        nowMs
      );
    } else {
      await client.$executeRawUnsafe(
        `INSERT INTO users (id, name, weight_unit, week_start, screen_prefs_json, screen_prefs_updated_at_ms, created_at, updated_at, updated_at_ms) VALUES (?, ?, 'LB', 2, '{"v":1,"cards":{"coach":{"mode":"hidden"}}}', 4000, ?, ?, ?)`,
        ids.userId,
        'APK Lifter',
        nowIso,
        nowIso,
        nowMs
      );
      await client.$executeRawUnsafe(
        `INSERT INTO exercises (id, name, muscle_group, accessory, allowed_heights, muscle_groups, place, sides, tracking, updated_at_ms) VALUES (?, ?, 'Chest', 'BAR', '3,4,5', '["Chest","Triceps"]', 'tonal', 'bilateral', 'reps', ?)`,
        ids.exerciseId,
        `APK Custom Press ${suffix}`,
        nowMs
      );
      const blocksJson = JSON.stringify([
        {
          id: 'blk-1',
          type: 'STRAIGHT_SET',
          rounds: 1,
          restBetweenSetsSec: 60,
          restAfterBlockSec: 90,
          items: [{ exerciseId: ids.exerciseId, targetSets: 2, targetReps: 10, targetWeightLb: 100 }],
        },
      ]);
      await client.$executeRawUnsafe(
        `INSERT INTO workout_templates (id, user_id, name, blocks_json, schedule_days_json, created_at, updated_at, updated_at_ms, archived_at_ms) VALUES (?, ?, ?, ?, '[2,4]', ?, ?, ?, NULL)`,
        ids.templateId,
        ids.userId,
        `APK Push Day ${suffix}`,
        blocksJson,
        nowIso,
        nowIso,
        nowMs
      );
      await client.$executeRawUnsafe(
        `INSERT INTO workout_sessions (id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms, prepared) VALUES (?, ?, ?, ?, ?, 1500, ?, 0)`,
        ids.sessionId,
        ids.userId,
        ids.templateId,
        nowIso,
        nowIso,
        nowMs
      );
      const planId = crypto.randomUUID();
      await client.$executeRawUnsafe('CREATE TABLE training_programs (id TEXT, user_id TEXT, name TEXT, created_at_ms INTEGER, cadence TEXT)');
      await client.$executeRawUnsafe('CREATE TABLE training_program_days (program_id TEXT, week INTEGER, day INTEGER, template_id TEXT)');
      await client.$executeRawUnsafe('CREATE TABLE program_shelves (user_id TEXT, data TEXT)');
      await client.$executeRawUnsafe('CREATE TABLE program_deletions (id TEXT, user_id TEXT, deleted_at_ms INTEGER, dirty_sync INTEGER)');
      await client.$executeRawUnsafe('INSERT INTO program_deletions VALUES (?, ?, ?, 0)', ids.deletedProgramId, ids.userId, nowMs);
      await client.$executeRawUnsafe("INSERT INTO training_programs VALUES (?, ?, 'Plan', ?, '1,3')", planId, ids.userId, nowMs);
      await client.$executeRawUnsafe('INSERT INTO training_program_days VALUES (?, 1, 1, ?)', planId, ids.templateId);
      await client.$executeRawUnsafe('INSERT INTO program_shelves VALUES (?, ?)', ids.userId,
        JSON.stringify({ userId: ids.userId, stars: ['favorite'], updatedAtMs: nowMs }));
      await client.$executeRawUnsafe('ALTER TABLE workout_sessions ADD COLUMN program_clocks TEXT');
      await client.$executeRawUnsafe('UPDATE workout_sessions SET program_clocks = ?', JSON.stringify({ [planId]: nowMs }));
      // Prepared (unadmitted) session — must be excluded just like exportRestoreBundle()
      await client.$executeRawUnsafe(
        `INSERT INTO workout_sessions (id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms, prepared) VALUES (?, ?, ?, ?, NULL, 0, ?, 1)`,
        ids.preparedSessionId,
        ids.userId,
        ids.templateId,
        nowIso,
        nowMs
      );
      await client.$executeRawUnsafe(
        `INSERT INTO set_logs (id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, target_reps, target_weight_lb, block_index, step_index, side, user_id, user_id_inferred, assisted_reps, assisted_volume_lb) VALUES (?, ?, ?, 1, 'chains', 15, 100, 10, 1000, ?, ?, 10, 100, 0, 0, 1, ?, 0, 2, 140)`,
        ids.setLogId,
        ids.sessionId,
        ids.exerciseId,
        nowIso,
        nowMs,
        ids.userId
      );
      // Inferred user_id must be normalized to null on import
      await client.$executeRawUnsafe(
        `INSERT INTO set_logs (id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, user_id_inferred) VALUES (?, ?, ?, 2, 'standard', 0, 100, 5, 500, ?, ?, ?, 1)`,
        ids.inferredSetLogId,
        ids.sessionId,
        ids.exerciseId,
        nowIso,
        nowMs,
        ids.userId
      );
      await client.$executeRawUnsafe(
        `INSERT INTO personal_records (id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms) VALUES (?, ?, ?, 133.3, 100, ?, ?)`,
        ids.prId,
        ids.userId,
        ids.exerciseId,
        nowIso,
        nowMs
      );
      await client.$executeRawUnsafe(
        `INSERT INTO friends (id, user_id, npub, pubkey_hex, display_name, created_at, updated_at, updated_at_ms) VALUES (?, ?, 'npub1apktest', 'deadbeef0123456789', 'Gym Buddy', ?, ?, ?)`,
        ids.friendId,
        ids.userId,
        nowIso,
        nowIso,
        nowMs
      );
    }

    await client.$disconnect();
    const buffer = await fs.promises.readFile(tmpPath);
    return { buffer, ids };
  } finally {
    await client.$disconnect().catch(() => {});
    for (const suffix of ['', '-wal', '-shm']) {
      await fs.promises.unlink(`${tmpPath}${suffix}`).catch(() => {});
    }
  }
}

describe('Admin JSON & SQLite Restore Endpoints', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let previousSettingsFile: string | undefined;
  let tempSettingsDir: string;
  const createdUserIds: string[] = [];
  const createdExerciseIds: string[] = [];

  beforeAll(async () => {
    previousSettingsFile = process.env.SWONAL_SETTINGS_FILE;
    tempSettingsDir = await fs.promises.mkdtemp(path.join(os.tmpdir(), 'swonal-restore-test-settings-'));
    process.env.SWONAL_SETTINGS_FILE = path.join(tempSettingsDir, 'settings.json');
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    try {
      if (createdUserIds.length > 0) {
        await prisma.friend.deleteMany({ where: { userId: { in: createdUserIds } } });
        await prisma.personalRecord.deleteMany({ where: { userId: { in: createdUserIds } } });
        await prisma.setLog.deleteMany({
          where: { session: { userId: { in: createdUserIds } } },
        });
        await prisma.workoutSession.deleteMany({ where: { userId: { in: createdUserIds } } });
        await prisma.trainingProgram.deleteMany({ where: { userId: { in: createdUserIds } } });
        await prisma.programDeletion.deleteMany({ where: { userId: { in: createdUserIds } } });
        await prisma.workoutTemplate.deleteMany({ where: { userId: { in: createdUserIds } } });
        await prisma.user.deleteMany({ where: { id: { in: createdUserIds } } });
      }
      if (createdExerciseIds.length > 0) {
        await prisma.exercise.deleteMany({ where: { id: { in: createdExerciseIds } } });
      }
      await srv?.close();
      await prisma.$disconnect();
    } finally {
      if (previousSettingsFile === undefined) {
        delete process.env.SWONAL_SETTINGS_FILE;
      } else {
        process.env.SWONAL_SETTINGS_FILE = previousSettingsFile;
      }
      invalidateRuntimeSettingsCache();
      if (tempSettingsDir) {
        await fs.promises.rm(tempSettingsDir, { recursive: true, force: true }).catch(() => {});
      }
    }
  });

  it('exports swonal-restore-bundle.json via GET /api/admin/restore/json and supports GET /api/admin/backup alias', async () => {
    const jsonRes = await fetch(`${baseUrl}/api/admin/restore/json`);
    expect(jsonRes.status).toBe(200);
    expect(jsonRes.headers.get('content-disposition')).toContain('swonal-restore-bundle.json');
    const body = (await jsonRes.json()) as {
      version: number;
      exportedAt: string;
      users: unknown[];
      exercises: unknown[];
      templates: unknown[];
      sessions: unknown[];
      setLogs: unknown[];
      personalRecords: unknown[];
      friends: unknown[];
    };
    expect(body.version).toBe(1);
    expect(typeof body.exportedAt).toBe('string');
    expect(Array.isArray(body.users)).toBe(true);
    expect(Array.isArray(body.exercises)).toBe(true);

    const dbRes = await fetch(`${baseUrl}/api/admin/backup`);
    expect(dbRes.status).toBe(200);
    const dbBuf = Buffer.from(await dbRes.arrayBuffer());
    expect(dbBuf.subarray(0, 16).toString('ascii')).toBe('SQLite format 3\0');
  });

  it('rejects GET /api/admin/restore/json with 413 when export exceeds 10 MiB', async () => {
    const oversizedExId = `oversized-json-ex-${RUN_ID}`;
    await prisma.exercise.create({
      data: {
        id: oversizedExId,
        name: `Oversized Notes ${RUN_ID}`,
        muscleGroup: 'CHEST',
        accessory: 'HANDLES',
        notes: 'x'.repeat(10 * 1024 * 1024 + 1024),
      },
    });
    try {
      const res = await fetch(`${baseUrl}/api/admin/restore/json`);
      expect(res.status).toBe(413);
      const body = (await res.json()) as {
        error: string;
        sizeBytes: number;
        maxBytes: number;
        maxSqliteBytes: number;
      };
      expect(body.sizeBytes).toBeGreaterThan(10 * 1024 * 1024);
      expect(body.maxBytes).toBe(10 * 1024 * 1024);
      expect(body.maxSqliteBytes).toBe(50 * 1024 * 1024);
      expect(body.error).toContain('/api/admin/backup/db');
      expect(body.error).toContain('50 MiB');
    } finally {
      await prisma.exercise.delete({ where: { id: oversizedExId } }).catch(() => {});
    }
  });

  it('restores an Android APK swonal-restore-bundle.json via POST /api/admin/restore/json idempotently', async () => {
    const nowMs = Date.now();
    const nowIso = new Date(nowMs).toISOString();
    const userId = `json-user-${RUN_ID}`;
    const exerciseId = `json-ex-${RUN_ID}`;
    const templateId = `json-tpl-${RUN_ID}`;
    const sessionId = `json-sess-${RUN_ID}`;
    const setLogId = `json-set-${RUN_ID}`;
    const prId = `json-pr-${RUN_ID}`;
    const friendId = `json-friend-${RUN_ID}`;
    createdUserIds.push(userId);
    createdExerciseIds.push(exerciseId);

    const apkBundle = {
      version: 1,
      exportedAt: nowIso,
      users: [
        {
          id: userId,
          name: 'JSON Restored Lifter',
          avatarColor: '#10B981',
          preferredMusicProvider: 'spotify',
          themeMode: 'dark',
          accentColor: '#00F0FF',
          weightUnit: 'LB',
          weekStart: 2,
          shareWorkouts: true,
          demoPipEnabled: true,
          createdAt: nowIso,
          updatedAt: nowIso,
          updatedAtMs: nowMs,
          deletedAtMs: null,
        },
      ],
      exercises: [
        {
          id: exerciseId,
          name: `JSON Restored Curl ${RUN_ID}`,
          muscleGroup: 'Arms',
          accessory: 'HANDLES',
          recommendedHeight: 1,
          recommendedRotation: 2,
          recommendedAngle: 1,
          allowedHeights: [1, 2],
          allowedRotations: [2],
          allowedAngles: [1],
          unilateral: false,
          muscleGroups: ['Arms'],
          place: 'tonal',
          sides: 'bilateral',
          tracking: 'reps',
          updatedAtMs: nowMs,
          deletedAtMs: null,
        },
      ],
      templates: [
        {
          id: templateId,
          userId,
          name: `JSON Arms Day ${RUN_ID}`,
          description: 'Restored from APK',
          blocksJson: JSON.stringify([
            {
              id: 'b1',
              type: 'STRAIGHT_SET',
              rounds: 1,
              restBetweenSetsSec: 60,
              restAfterBlockSec: 90,
              items: [{ exerciseId, targetSets: 1, targetReps: 12, targetWeightLb: 35 }],
            },
          ]),
          scheduleDays: [1, 4],
          createdAt: nowIso,
          updatedAt: nowIso,
          updatedAtMs: nowMs,
          deletedAtMs: null,
          archivedAtMs: null,
        },
      ],
      sessions: [
        {
          id: sessionId,
          userId,
          templateId,
          startedAt: nowIso,
          completedAt: nowIso,
          totalVolume: 420,
          updatedAtMs: nowMs,
          deletedAtMs: null,
          revisionMs: nowMs,
        },
      ],
      setLogs: [
        {
          id: setLogId,
          sessionId,
          exerciseId,
          setNumber: 1,
          mode: 'eccentric',
          modifierPct: 20,
          weightLb: 35,
          repsCompleted: 12,
          volumeLb: 420,
          targetReps: 12,
          targetWeightLb: 35,
          blockIndex: 0,
          stepIndex: 0,
          timestamp: nowIso,
          updatedAtMs: nowMs,
          userId,
          deletedAtMs: null,
          revisionMs: nowMs,
        },
      ],
      personalRecords: [
        {
          id: prId,
          userId,
          exerciseId,
          oneRepMaxEst: 49,
          maxWeightLb: 35,
          updatedAt: nowIso,
          updatedAtMs: nowMs,
        },
      ],
      friends: [
        {
          id: friendId,
          userId,
          npub: 'npub1jsontest',
          pubkeyHex: 'abcdef0123456789',
          displayName: 'JSON Friend',
          createdAt: nowIso,
          updatedAt: nowIso,
          updatedAtMs: nowMs,
          deletedAtMs: null,
        },
      ],
    };

    const res = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(apkBundle),
    });
    expect(res.status).toBe(200);
    const result = (await res.json()) as {
      ok: boolean;
      restoredUsers: number;
      restoredExercises: number;
      restoredTemplates: number;
      restoredSessions: number;
      restoredSetLogs: number;
      restoredPersonalRecords: number;
      restoredFriends: number;
    };
    expect(result.ok).toBe(true);
    expect(result.restoredUsers).toBe(1);
    expect(result.restoredExercises).toBe(1);
    expect(result.restoredTemplates).toBe(1);
    expect(result.restoredSessions).toBe(1);
    expect(result.restoredSetLogs).toBe(1);
    expect(result.restoredPersonalRecords).toBe(1);
    expect(result.restoredFriends).toBe(1);

    // Verify rows landed in Prisma tables
    const user = await prisma.user.findUnique({ where: { id: userId } });
    expect(user?.name).toBe('JSON Restored Lifter');
    expect(user?.weekStart).toBe(2);

    const session = await prisma.workoutSession.findUnique({
      where: { id: sessionId },
      include: { setLogs: true },
    });
    expect(session?.totalVolume).toBe(420);
    expect(session?.setLogs).toHaveLength(1);
    expect(session?.setLogs[0].targetReps).toBe(12);

    const pr = await prisma.personalRecord.findUnique({
      where: { userId_exerciseId: { userId, exerciseId } },
    });
    expect(pr?.maxWeightLb).toBe(35);

    const friend = await prisma.friend.findUnique({
      where: { userId_pubkeyHex: { userId, pubkeyHex: 'abcdef0123456789' } },
    });
    expect(friend?.displayName).toBe('JSON Friend');

    // Re-POSTing the exact same bundle is idempotent
    const res2 = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(apkBundle),
    });
    expect(res2.status).toBe(200);
    expect((await prisma.setLog.findMany({ where: { sessionId } })).length).toBe(1);
  });

  it('accepts >2MB JSON restore payloads (up to 10MB) and rejects invalid JSON payloads with 400', async () => {
    const bigPayload = {
      version: 1,
      exportedAt: new Date().toISOString(),
      users: [],
      exercises: [],
      templates: [],
      sessions: [],
      setLogs: [],
      personalRecords: [],
      friends: [],
      _padding: 'x'.repeat(2_500_000),
    };
    const bigRes = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(bigPayload),
    });
    expect(bigRes.status).toBe(200);

    const badShapeRes = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ unrelated: true }),
    });
    expect(badShapeRes.status).toBe(400);

    const badJsonRes = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{not-valid-json',
    });
    expect(badJsonRes.status).toBe(400);
  });

  it('imports an Android APK snake_case swonal-backup.db via POST /api/admin/restore/db', async () => {
    const { buffer, ids } = await buildAndroidKioskSqliteBuffer({ legacySchema: false });
    createdUserIds.push(ids.userId);
    createdExerciseIds.push(ids.exerciseId);

    const res = await fetch(`${baseUrl}/api/admin/restore/db`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: new Uint8Array(buffer),
    });
    const body = (await res.json()) as {
      ok: boolean;
      error?: string;
      details?: unknown;
      sourceSchema: string;
      restoredUsers: number;
      restoredExercises: number;
      restoredTemplates: number;
      restoredSessions: number;
      restoredSetLogs: number;
      restoredPersonalRecords: number;
      restoredFriends: number;
    };
    expect(res.status, JSON.stringify(body)).toBe(200);
    expect(body.ok).toBe(true);
    expect(body.sourceSchema).toBe('android-kiosk');
    expect(body.restoredUsers).toBe(1);
    expect(body.restoredExercises).toBe(1);
    expect(body.restoredTemplates).toBe(1);
    expect(body.restoredSessions).toBe(1);
    expect(body.restoredSetLogs).toBe(2);
    expect(body.restoredPersonalRecords).toBe(1);
    expect(body.restoredFriends).toBe(1);
    const lifter = await prisma.user.findUniqueOrThrow({ where: { id: ids.userId } });
    expect(JSON.parse(lifter.screenPrefsJson ?? 'null')).toEqual({ v: 1, cards: { coach: { mode: 'hidden' } } });
    expect(lifter.screenPrefsUpdatedAtMs).toBe(4000);

    // Restore the same data through both SQLite layouts, including the linked workout clock.
    const where = { userId: ids.userId };
    const plan = await prisma.trainingProgram.findFirstOrThrow({ where, include: { days: true } });
    const deletionKey = { id_userId: { id: ids.deletedProgramId, userId: ids.userId } };
    const deletion = await prisma.programDeletion.findUniqueOrThrow({ where: deletionKey });
    const { id: deletedId, userId: deletedOwner, deletedAtMs } = deletion;
    const json = await (await fetch(baseUrl + '/api/admin/restore/json')).json();
    expect(json.programDeletions).toContainEqual({ id: deletedId, userId: deletedOwner, deletedAtMs });
    await prisma.programDeletion.delete({ where: deletionKey });
    const imported = await fetch(baseUrl + '/api/admin/restore/json', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ programDeletions: [{ id: deletedId, userId: deletedOwner, deletedAtMs }] }),
    });
    expect(await imported.json()).toMatchObject({ ok: true, acceptedCounts: { programDeletions: 1 } });

    expect(plan.cadence).toBe('[1,3]');
    expect(plan.days.map(day => day.templateId)).toEqual([ids.templateId]);
    const verifyAttribution = async () => {
      const shelf = await prisma.programShelf.findUniqueOrThrow({ where });
      expect(JSON.parse(shelf.data).stars).toEqual(['favorite']);
      const session = await prisma.workoutSession.findUniqueOrThrow({ where: { id: ids.sessionId } });
      expect(JSON.parse(session.programClocks!)).toEqual({ [plan.id]: plan.createdAt.getTime() });
    };
    await verifyAttribution();
    const snapshot = await fetch(baseUrl + '/api/admin/backup/db');
    expect(snapshot.status).toBe(200);
    const bytes = new Uint8Array(await snapshot.arrayBuffer());
    await prisma.trainingProgram.delete({ where: { id: plan.id } });
    await prisma.programDeletion.delete({ where: deletionKey });
    await prisma.programShelf.delete({ where });
    await prisma.workoutSession.update({ where: { id: ids.sessionId }, data: { programClocks: null } });
    const restored = await fetch(baseUrl + '/api/admin/restore/db', {
      method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: bytes,
    });
    expect(await restored.json()).toMatchObject({ ok: true, rejectedPrograms: [], conflictingPrograms: [] });
    expect(await prisma.trainingProgram.findUnique({ where: { id: plan.id }, include: { days: true } }))
      .toMatchObject({ cadence: plan.cadence, days: plan.days, runJson: plan.runJson });
    await verifyAttribution();
    expect(await prisma.programDeletion.findUnique({ where: deletionKey })).toMatchObject({ deletedAtMs });

    // Prepared session must NOT be imported
    expect(await prisma.workoutSession.findUnique({ where: { id: ids.preparedSessionId } })).toBeNull();

    // Explicit lifter kept; inferred lifter normalized to null
    const explicitSet = await prisma.setLog.findUnique({ where: { id: ids.setLogId } });
    expect(explicitSet?.userId).toBe(ids.userId);
    expect(explicitSet?.assistedReps).toBe(2);
    expect(explicitSet?.assistedVolumeLb).toBe(140);
    expect(explicitSet?.side).toBe(1);

    const inferredSet = await prisma.setLog.findUnique({ where: { id: ids.inferredSetLogId } });
    expect(inferredSet?.userId).toBeNull();

    const user = await prisma.user.findUnique({ where: { id: ids.userId } });
    expect(user?.weekStart).toBe(2);
  });

  it('imports an older Android APK swonal-backup.db missing newer optional columns', async () => {
    const { buffer, ids } = await buildAndroidKioskSqliteBuffer({ legacySchema: true });
    createdUserIds.push(ids.userId);
    createdExerciseIds.push(ids.exerciseId);

    const res = await fetch(`${baseUrl}/api/admin/restore/db`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: new Uint8Array(buffer),
    });
    const body = (await res.json()) as { ok: boolean; error?: string; details?: unknown; sourceSchema: string; restoredSessions: number };
    expect(res.status, JSON.stringify(body)).toBe(200);
    expect(body.ok).toBe(true);
    expect(body.sourceSchema).toBe('android-kiosk');
    expect(body.restoredSessions).toBe(1);

    const user = await prisma.user.findUnique({ where: { id: ids.userId } });
    expect(user?.name).toBe('Legacy Kiosk Lifter');
    expect(user?.weightUnit).toBe('KG');
  });

  it('imports a Prisma server SQLite backup snapshot via POST /api/admin/restore/db and rejects invalid files', async () => {
    const snapshotRes = await fetch(`${baseUrl}/api/admin/backup/db`);
    expect(snapshotRes.status).toBe(200);
    const snapshotBuf = Buffer.from(await snapshotRes.arrayBuffer());

    const res = await fetch(`${baseUrl}/api/admin/restore/db`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: new Uint8Array(snapshotBuf),
    });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { ok: boolean; sourceSchema: string };
    expect(body.ok).toBe(true);
    expect(body.sourceSchema).toBe('server-prisma');

    const badRes = await fetch(`${baseUrl}/api/admin/restore/db`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: Buffer.from('not a sqlite database'),
    });
    expect(badRes.status).toBe(400);
  });

  it('preserves source LWW versions across sequential restores, rejects malformed template blocks, and keeps Demo PiP on Prisma DB import', async () => {
    const userId = `lww-user-${RUN_ID}`;
    const badTplId = `bad-tpl-${RUN_ID}`;
    const nullBlockTplId = `null-block-tpl-${RUN_ID}`;
    createdUserIds.push(userId);

    const t1 = Date.now() - 60_000;
    const t2 = Date.now() - 30_000;
    const apkCursorBeforeRestore = Date.now() - 10_000;

    // 1. Restore older snapshot (t1) with malformed template blocksJson (invalid JSON & [null])
    const r1 = await fetch(`${baseUrl}/API/admin/restore/json/`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        version: 1,
        users: [{ id: userId, name: 'Older Name', updatedAtMs: t1, demoPipEnabled: false }],
        templates: [
          { id: badTplId, userId, name: 'Broken JSON', blocksJson: '{not-json', updatedAtMs: t1 },
          { id: nullBlockTplId, userId, name: 'Null Block', blocksJson: '[null]', updatedAtMs: t1 },
        ],
      }),
    });
    expect(r1.status).toBe(200);
    const b1 = (await r1.json()) as {
      restoredUsers: number;
      restoredTemplates: number;
      rejectedTemplates: Array<{ id: string }>;
    };
    expect(b1.restoredUsers).toBe(1);
    expect(b1.restoredTemplates).toBe(0);
    expect(b1.rejectedTemplates.map((t) => t.id)).toEqual(expect.arrayContaining([badTplId, nullBlockTplId]));
    expect(await prisma.workoutTemplate.findUnique({ where: { id: badTplId } })).toBeNull();
    expect(await prisma.workoutTemplate.findUnique({ where: { id: nullBlockTplId } })).toBeNull();
    expect(getDemoPipEnabled(userId)).toBe(false);

    // 1b. A paired APK pulling with cursor > t1 (before restore) still receives the restored profile
    const pullRes = await fetch(`${baseUrl}/api/sync/pull?since=${apkCursorBeforeRestore}`);
    expect(pullRes.status).toBe(200);
    const pulled = (await pullRes.json()) as { users: Array<{ id: string }> };
    expect(pulled.users.map((u) => u.id)).toContain(userId);

    // 2. Restore newer snapshot (t2) — must win over t1 even though t1 was imported at Date.now()
    const r2 = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        version: 1,
        users: [{ id: userId, name: 'Newer Name', updatedAtMs: t2, demoPipEnabled: false }],
      }),
    });
    expect(r2.status).toBe(200);
    expect((await prisma.user.findUnique({ where: { id: userId } }))?.name).toBe('Newer Name');

    // 3. Import Prisma SQLite snapshot — must NOT reset user's Demo PiP from false to true
    setDemoPipEnabled(userId, false);
    const snapRes = await fetch(`${baseUrl}/api/admin/backup/db`);
    expect(snapRes.status).toBe(200);
    const snapBuf = Buffer.from(await snapRes.arrayBuffer());
    const dbImportRes = await fetch(`${baseUrl}/api/admin/restore/db/`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: new Uint8Array(snapBuf),
    });
    expect(dbImportRes.status).toBe(200);
    expect(getDemoPipEnabled(userId)).toBe(false);
  });

  it('restores nativeBlocksJson from portable sync exports instead of overwriting with empty blocksJson', async () => {
    const userId = `portable-user-${RUN_ID}`;
    const exId = `portable-ex-${RUN_ID}`;
    const tplId = `portable-tpl-${RUN_ID}`;
    const missingExTplId = `portable-missing-ex-tpl-${RUN_ID}`;
    createdUserIds.push(userId);
    createdExerciseIds.push(exId);

    const nativeBlocks = JSON.stringify([
      {
        id: 'b1',
        type: 'STRAIGHT_SET',
        rounds: 1,
        restBetweenSetsSec: 60,
        restAfterBlockSec: 90,
        items: [
          {
            exerciseId: exId,
            targetSets: 1,
            targetReps: 8,
            targetWeightLb: 20,
            mode: 'chains',
          },
        ],
      },
    ]);
    const missingBlocks = JSON.stringify([
      {
        id: 'b1',
        type: 'STRAIGHT_SET',
        rounds: 1,
        restBetweenSetsSec: 60,
        restAfterBlockSec: 90,
        items: [
          {
            exerciseId: `nonexistent-ex-${RUN_ID}`,
            targetSets: 1,
            targetReps: 8,
            targetWeightLb: 20,
          },
        ],
      },
    ]);

    const res = await fetch(`${baseUrl}/api/admin/restore/json`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        version: 1,
        users: [{ id: userId, name: 'Portable Lifter', updatedAtMs: Date.now() }],
        exercises: [{ id: exId, name: `Portable Ex ${RUN_ID}`, muscleGroup: 'CHEST', updatedAtMs: Date.now() }],
        templates: [
          {
            id: tplId,
            userId,
            name: 'Portable Program Target Routine',
            blocksJson: '[]',
            nativeBlocksJson: nativeBlocks,
            updatedAtMs: Date.now(),
          },
          {
            id: missingExTplId,
            userId,
            name: 'Portable Missing Exercise',
            blocksJson: '[]',
            nativeBlocksJson: missingBlocks,
            updatedAtMs: Date.now(),
          },
        ],
      }),
    });
    expect(res.status).toBe(200);
    const body = (await res.json()) as {
      restoredTemplates: number;
      rejectedTemplates: Array<{ id: string; unknownExerciseIds: string[] }>;
    };
    expect(body.restoredTemplates).toBe(1);
    expect(body.rejectedTemplates.map((t) => t.id)).toContain(missingExTplId);

    const stored = await prisma.workoutTemplate.findUnique({ where: { id: tplId } });
    expect(stored?.blocksJson).toBe(nativeBlocks);
    expect(await prisma.workoutTemplate.findUnique({ where: { id: missingExTplId } })).toBeNull();
  });
});
