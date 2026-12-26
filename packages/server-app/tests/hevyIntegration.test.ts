import fs from 'fs';
import os from 'os';
import path from 'path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import {
  hevyKgToSwonalLb,
  HevyReadService,
  inferHevyExerciseDefaults,
} from '../src/server/integrations/hevyClient';
import {
  hevyKgToSwonalLb as clientHevyKgToSwonalLb,
  rawHevyLb as clientRawHevyLb,
  suggestedWeightModeForSwonalExercise,
  suggestTonalAlternatives,
} from '../src/client/src/utils/hevySuggestions';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';

const SYNTHETIC_ROUTINES_PAGE = {
  page: 1,
  page_count: 1,
  routines: [
    {
      id: 'routine-pull-sample',
      title: 'Sample Pull',
      folder_id: null,
      updated_at: '2026-12-23T20:39:44.639Z',
      created_at: '2026-12-06T11:40:22.790Z',
      exercises: [
        {
          index: 0,
          title: 'Stretching',
          notes: 'thread the needle',
          pinned_notes: [],
          exercise_template_id: '527DA061',
          superset_id: null,
          rest_seconds: 0,
          sets: [{ index: 0, type: 'normal', weight_kg: null, reps: null, duration_seconds: 45 }],
        },
        {
          index: 1,
          title: 'Lat Pulldown (Cable)',
          notes: null,
          pinned_notes: [],
          exercise_template_id: '6A6C31A5',
          superset_id: null,
          rest_seconds: 120,
          sets: [
            { index: 0, type: 'normal', weight_kg: 49.895220037920375, reps: null, rep_range: { start: 8, end: 10 } },
            { index: 1, type: 'normal', weight_kg: 49.895220037920375, reps: null, rep_range: { start: 8, end: 10 } },
          ],
        },
        {
          index: 2,
          title: 'Pinwheel Curl (Dumbbell)',
          notes: null,
          pinned_notes: [],
          exercise_template_id: '942BAD12',
          superset_id: null,
          rest_seconds: 60,
          sets: [{ index: 0, type: 'normal', weight_kg: 10.432636917019714, reps: 10 }],
        },
      ],
    },
    {
      id: 'routine-push-sample',
      title: 'Sample Push',
      folder_id: null,
      updated_at: '2026-12-22T21:33:23.052Z',
      created_at: '2026-12-06T11:34:55.232Z',
      exercises: [
        {
          index: 0,
          title: 'Bench Press (Dumbbell)',
          notes: null,
          pinned_notes: [],
          exercise_template_id: '3601968B',
          superset_id: null,
          rest_seconds: 120,
          sets: [{ index: 0, type: 'normal', weight_kg: 54.43114913227677, reps: null, rep_range: { start: 8, end: 10 } }],
        },
      ],
    },
  ],
};

const SYNTHETIC_WORKOUTS_PAGE = {
  page: 1,
  page_count: 1,
  workouts: [
    {
      id: 'workout-pull-1',
      title: 'Sample Pull',
      routine_id: 'routine-pull-sample',
      start_time: '2026-12-23T19:49:30+00:00',
      end_time: '2026-12-23T20:39:42+00:00',
      updated_at: '2026-12-23T20:39:44.768Z',
      created_at: '2026-12-23T20:39:44.768Z',
      exercises: [
        {
          index: 0,
          title: 'Lat Pulldown (Cable)',
          exercise_template_id: '6A6C31A5',
          sets: [
            { index: 0, type: 'normal', weight_kg: 53.07037040396985, reps: 10 },
            { index: 1, type: 'normal', weight_kg: 54.88474204171241, reps: 10 },
          ],
        },
      ],
    },
    {
      id: 'workout-push-1',
      title: 'Sample Push',
      routine_id: 'routine-push-sample',
      start_time: '2026-12-22T20:52:49+00:00',
      end_time: '2026-12-22T21:33:03+00:00',
      updated_at: '2026-12-22T21:33:23.259Z',
      created_at: '2026-12-22T21:33:23.259Z',
      exercises: [
        {
          index: 0,
          title: 'Bench Press (Dumbbell)',
          exercise_template_id: '3601968B',
          sets: [{ index: 0, type: 'normal', weight_kg: 54.43114913227677, reps: 10 }],
        },
      ],
    },
  ],
};

describe('Hevy Pro v1 Read-Only Integration', () => {
  let settingsFile: string;
  let srv: SwonalServerHandle;
  let appBase: string;

  beforeAll(async () => {
    settingsFile = path.join(os.tmpdir(), `swonal-hevy-test-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0 });
    appBase = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await srv.close();
    delete process.env.SWONAL_SETTINGS_FILE;
    invalidateRuntimeSettingsCache();
    if (fs.existsSync(settingsFile)) fs.unlinkSync(settingsFile);
  });

  it('converts Hevy weight_kg to Swonal lb accurately for per_arm vs total and off-Tonal', () => {
    // 49.895220037920375 kg == 110 lb
    expect(hevyKgToSwonalLb(49.895220037920375, 'per_arm', false)).toBe(110);
    expect(hevyKgToSwonalLb(49.895220037920375, 'total', false)).toBe(55);

    // 68.94612223421724 kg == 152 lb -> 76 lb per arm for Smart Bar
    expect(hevyKgToSwonalLb(68.94612223421724, 'total', false)).toBe(76);

    // Light dumbbell (1.134 kg == 2.5 lb) allowed off-Tonal, clamped to 5 lb on-Tonal
    expect(hevyKgToSwonalLb(1.13398, 'per_arm', true)).toBe(2.5);
    expect(hevyKgToSwonalLb(1.13398, 'per_arm', false)).toBe(5);

    expect(hevyKgToSwonalLb(null, 'per_arm', true)).toBeNull();
    expect(hevyKgToSwonalLb(0, 'total', false)).toBeNull();
  });

  it('infers off-Tonal for dumbbell moves and total weight_mode for barbell/lat pulldown moves', () => {
    const dbBench = inferHevyExerciseDefaults({
      title: 'Bench Press (Dumbbell)',
      equipment: 'dumbbell',
      hasWeights: true,
      hasDurationOnly: false,
    });
    expect(dbBench.isOffTonal).toBe(true);

    const rdl = inferHevyExerciseDefaults({
      title: 'Romanian Deadlift (Barbell)',
      equipment: 'barbell',
      hasWeights: true,
      hasDurationOnly: false,
    });
    expect(rdl.isOffTonal).toBe(false);
    expect(rdl.accessory).toBe('BAR');
    expect(rdl.weightMode).toBe('total');

    const singleArm = inferHevyExerciseDefaults({
      title: 'Single Arm Cable Row',
      equipment: 'machine',
      hasWeights: true,
      hasDurationOnly: false,
    });
    expect(singleArm.isOffTonal).toBe(false);
    expect(singleArm.weightMode).toBe('per_arm');
    expect(singleArm.sides).toBe('one-side');
  });

  it('stores Hevy API key locally without exposing it over status endpoints', async () => {
    const secret = 'hevy-local-secret-key-xyz';
    const saveRes = await fetch(`${appBase}/api/integrations/hevy/config`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ apiKey: secret }),
    });
    expect(saveRes.status).toBe(200);
    const savedText = await saveRes.text();
    expect(savedText).not.toContain(secret);
    const saved = JSON.parse(savedText);
    expect(saved.configured).toBe(true);
    expect(saved.readOnly).toBe(true);

    const statusRes = await fetch(`${appBase}/api/integrations/hevy/status`);
    expect(statusRes.status).toBe(200);
    const statusText = await statusRes.text();
    expect(statusText).not.toContain(secret);
    expect(JSON.parse(statusText).configured).toBe(true);
  });

  it('syncs Hevy v1 routines & workouts strictly via GET and updates mappings cleanly', async () => {
    const routinesSample = SYNTHETIC_ROUTINES_PAGE;
    const workoutsPage = SYNTHETIC_WORKOUTS_PAGE;

    const calls: Array<{ method: string; url: string; apiKey: string | null }> = [];
    const mockFetch = async (url: string, init: RequestInit): Promise<Response> => {
      const headers = new Headers(init.headers);
      calls.push({
        method: (init.method ?? 'GET').toUpperCase(),
        url,
        apiKey: headers.get('api-key'),
      });
      if (url.includes('/v1/routines')) {
        return new Response(JSON.stringify(routinesSample), { status: 200 });
      }
      if (url.includes('/v1/workouts')) {
        return new Response(JSON.stringify(workoutsPage), { status: 200 });
      }
      if (url.includes('/v1/exercise_history/')) {
        // Return a newer history weight for Pinwheel Curl (942BAD12) which isn't in workoutsSample
        if (url.endsWith('/942BAD12')) {
          return new Response(
            JSON.stringify({
              exercise_history: [
                {
                  workout_id: 'hist-w1',
                  workout_start_time: '2026-12-18T12:00:00Z',
                  exercise_template_id: '942BAD12',
                  weight_kg: 11.339822735890994, // 25.0 lb
                  reps: 10,
                  set_type: 'normal',
                },
              ],
            }),
            { status: 200 }
          );
        }
        return new Response(JSON.stringify({ exercise_history: [] }), { status: 200 });
      }
      return new Response(JSON.stringify({ error: 'not found' }), { status: 404 });
    };

    const user = await prisma.user.create({
      data: { name: 'Hevy Test Lifter', weightUnit: 'LB' },
    });

    const svc = new HevyReadService({
      prisma,
      baseUrl: 'https://api.hevyapp.com',
      fetchFn: mockFetch,
    });
    await svc.updateConfig({ apiKey: 'test-hevy-key-123' });

    const summary = await svc.syncFromHevy(user.id, { maxWorkoutPages: 1 });
    expect(summary.routinesSynced).toBe(routinesSample.routines.length);
    expect(summary.routinesCreated).toBe(routinesSample.routines.length);
    expect(summary.routinesUpdated).toBe(0);
    expect(summary.exerciseHistoryLookups).toBeGreaterThan(0);

    // Strictly GET-only toward https://api.hevyapp.com with api-key header
    expect(calls.length).toBeGreaterThan(0);
    expect(calls.every((c) => c.method === 'GET')).toBe(true);
    expect(calls.every((c) => c.url.startsWith('https://api.hevyapp.com/v1/'))).toBe(true);
    expect(calls.every((c) => c.apiKey === 'test-hevy-key-123')).toBe(true);

    // Pinwheel Curl (Dumbbell) picked up 25.0 lb from /v1/exercise_history/942BAD12 and flagged off-Tonal
    const mappings = await svc.listMappings();
    const pinwheel = mappings.find((m) => m.hevyTemplateId === '942BAD12');
    expect(pinwheel).toBeDefined();
    expect(pinwheel?.isOffTonal).toBe(true);
    expect(pinwheel?.lastWeightLb).toBe(25);

    // Lat Pulldown (Cable) 54.8847 kg = 121 lb total -> 60.5 lb per arm (total mode)
    const lat = mappings.find((m) => m.hevyTemplateId === '6A6C31A5');
    expect(lat).toBeDefined();
    expect(lat?.isOffTonal).toBe(false);
    expect(lat?.weightMode).toBe('total');
    expect(lat?.lastWeightLb).toBe(60.5);

    // Verify synced "Sample Pull" template has autoWeight=false and targetWeightLb=60.5 for Lat Pulldown
    const pullTpl = await prisma.workoutTemplate.findFirst({
      where: { userId: user.id, name: 'Sample Pull', deletedAt: null },
    });
    expect(pullTpl).not.toBeNull();
    const blocks = JSON.parse(pullTpl!.blocksJson) as Array<{
      items: Array<{ exerciseId: string; targetWeightLb: number; autoWeight: boolean }>;
    }>;
    const latItem = blocks.flatMap((b) => b.items).find((i) => i.exerciseId === lat!.swonalExerciseId);
    expect(latItem?.targetWeightLb).toBe(60.5);
    expect(latItem?.autoWeight).toBe(false);

    // Update mapping weightMode for Bench Press (Dumbbell) -> 'total' (120 lb -> 60 lb per DB)
    const updatedBench = await svc.updateMapping('3601968B', { weightMode: 'total' });
    expect(updatedBench.weightMode).toBe('total');
    expect(updatedBench.lastWeightLb).toBe(60);
    expect(updatedBench.autoMapped).toBe(false);

    // Re-sync is idempotent (updates existing templates, preserves custom mapping)
    const resync = await svc.syncFromHevy(user.id, { maxWorkoutPages: 1 });
    expect(resync.routinesCreated).toBe(0);
    expect(resync.routinesUpdated).toBe(routinesSample.routines.length);

    // Switching a built-in Tonal catalog mapping (Lat Pulldown) to Off-Tonal auto-links an off-tonal exercise
    const offTonalLat = await svc.updateMapping('6A6C31A5', { isOffTonal: true });
    expect(offTonalLat.isOffTonal).toBe(true);
    expect(offTonalLat.swonalExercisePlace).toBe('off-tonal');
    expect(offTonalLat.swonalExerciseId).not.toBe(lat!.swonalExerciseId);

    // Switching an Off-Tonal dumbbell move onto Tonal with a specific attachment (HANDLES) sets place='tonal' & HANDLES
    const handlesBench = await svc.updateMapping('3601968B', {
      isOffTonal: false,
      tonalAccessory: 'HANDLES',
    });
    expect(handlesBench.isOffTonal).toBe(false);
    expect(handlesBench.swonalExercisePlace).toBe('tonal');
    const handlesBenchEx = await prisma.exercise.findUnique({
      where: { id: handlesBench.swonalExerciseId! },
    });
    expect(handlesBenchEx?.accessory).toBe('HANDLES');
    expect(handlesBenchEx?.recommendedHeight).toBe(1);
    expect(handlesBenchEx?.recommendedRotation).toBe(4);

    // Phase 2: Manual override via Companion REST endpoints + Reset to Auto + re-sync preservation
    const listRes = await fetch(`${appBase}/api/integrations/hevy/mappings`);
    expect(listRes.status).toBe(200);
    const listed = (await listRes.json()) as Array<{ hevyTemplateId: string; autoMapped: boolean }>;
    expect(listed.some((m) => m.hevyTemplateId === '3601968B')).toBe(true);

    // Override Bench Press (Dumbbell) via PUT /api/integrations/hevy/mappings/:id
    const manualEx = await prisma.exercise.create({
      data: {
        name: 'Custom Cable Chest Press',
        muscleGroup: 'Chest',
        accessory: 'HANDLES',
        place: 'tonal',
        sides: 'together',
        unilateral: false,
        tracking: 'reps',
      },
    });
    const putRes = await fetch(`${appBase}/api/integrations/hevy/mappings/3601968B`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        swonalExerciseId: manualEx.id,
        weightMode: 'total',
        isOffTonal: false,
      }),
    });
    expect(putRes.status).toBe(200);
    const overridden = (await putRes.json()) as {
      swonalExerciseId: string;
      weightMode: string;
      isOffTonal: boolean;
      autoMapped: boolean;
      lastWeightLb: number;
    };
    expect(overridden.swonalExerciseId).toBe(manualEx.id);
    expect(overridden.weightMode).toBe('total');
    expect(overridden.isOffTonal).toBe(false);
    expect(overridden.autoMapped).toBe(false);
    expect(overridden.lastWeightLb).toBe(60);

    // Re-running Sync from Hevy with a NEWER workout weight preserves manual swonalExerciseId/weightMode/isOffTonal
    // while updating lastWeightLb from the new Hevy weight using the preserved 'total' mode (140 lb / 2 = 70 lb).
    const newerWorkoutsPage = {
      ...workoutsPage,
      workouts: [
        {
          ...workoutsPage.workouts[0],
          id: 'workout-newer-override-test',
          start_time: '2026-12-25T15:00:00+00:00',
          end_time: '2026-12-25T15:45:00+00:00',
          exercises: [
            {
              index: 0,
              title: 'Bench Press (Dumbbell)',
              exercise_template_id: '3601968B',
              sets: [{ index: 0, type: 'normal', weight_kg: 63.5029318, reps: 8 }], // 140.0 lb
            },
          ],
        },
        ...workoutsPage.workouts,
      ],
    };
    const svcNewer = new HevyReadService({
      prisma,
      baseUrl: 'https://api.hevyapp.com',
      fetchFn: async (url: string, init: RequestInit) => {
        if (url.includes('/v1/workouts')) {
          return new Response(JSON.stringify(newerWorkoutsPage), { status: 200 });
        }
        return mockFetch(url, init);
      },
    });
    await svcNewer.syncFromHevy(user.id, { maxWorkoutPages: 1 });
    const afterResync = (await svcNewer.listMappings()).find((m) => m.hevyTemplateId === '3601968B');
    expect(afterResync?.swonalExerciseId).toBe(manualEx.id);
    expect(afterResync?.weightMode).toBe('total');
    expect(afterResync?.isOffTonal).toBe(false);
    expect(afterResync?.autoMapped).toBe(false);
    expect(afterResync?.lastWeightLb).toBe(70);

    // Reset to Auto via POST /api/integrations/hevy/mappings/:id/reset restores inferred defaults locally
    const resetRes = await fetch(`${appBase}/api/integrations/hevy/mappings/3601968B/reset`, {
      method: 'POST',
    });
    expect(resetRes.status).toBe(200);
    const resetBody = (await resetRes.json()) as {
      autoMapped: boolean;
      isOffTonal: boolean;
      weightMode: string;
      lastWeightLb: number;
    };
    expect(resetBody.autoMapped).toBe(true);
    expect(resetBody.isOffTonal).toBe(true);
    expect(resetBody.weightMode).toBe('per_arm');
    expect(resetBody.lastWeightLb).toBe(140);

    // Per-item hevyTemplateId provenance survives block removal/reordering without clobbering other exercises
    const pullTplAfter = await prisma.workoutTemplate.findFirst({
      where: { userId: user.id, name: 'Sample Pull', deletedAt: null },
    });
    const parsedPullBlocks = JSON.parse(pullTplAfter!.blocksJson) as Array<{
      blockType: string;
      restSeconds: number;
      items: Array<{ exerciseId: string; hevyTemplateId?: string; targetWeightLb: number }>;
    }>;
    expect(parsedPullBlocks.flatMap((b) => b.items).every((i) => Boolean(i.hevyTemplateId))).toBe(true);

    // Resetting an import-owned custom exercise preserves comma-separated allowed arm positions
    // and includes the restored recommended position without corrupting the stored format.
    const pinwheelBeforeReset = (await svc.listMappings()).find((m) => m.hevyTemplateId === '942BAD12');
    expect(pinwheelBeforeReset?.swonalExerciseId).toBeTruthy();
    await prisma.exercise.update({
      where: { id: pinwheelBeforeReset!.swonalExerciseId! },
      data: { recommendedHeight: 4, allowedHeights: '4' },
    });
    const resetPinwheel = await svc.resetMappingToAuto('942BAD12');
    const pinwheelExAfter = await prisma.exercise.findUnique({
      where: { id: resetPinwheel.swonalExerciseId! },
    });
    expect(pinwheelExAfter?.recommendedHeight).toBe(1);
    expect(pinwheelExAfter?.allowedHeights).toBe('1,4');

    // Bad validation inputs return 400 (not 502)
    const badSyncRes = await fetch(`${appBase}/api/integrations/hevy/sync`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ maxWorkoutPages: 0 }),
    });
    expect(badSyncRes.status).toBe(400);

    const badKeyRes = await fetch(`${appBase}/api/integrations/hevy/config`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ apiKey: 'secret\nnewline' }),
    });
    expect(badKeyRes.status).toBe(400);
  });

  it('suggests relevant on-Tonal alternatives for Hevy dumbbell and cable moves', () => {
    const catalog = JSON.parse(
      fs.readFileSync(path.resolve(__dirname, '../../../packages/catalog/exercises.json'), 'utf8')
    ).exercises as Array<{
      id: string;
      key: string;
      name: string;
      muscleGroup: string;
      accessory: 'HANDLES' | 'BAR' | 'ROPE' | 'ANKLE_STRAPS' | 'BODYWEIGHT';
      recommendedHeight: number;
      recommendedRotation: number;
      recommendedAngle: number;
      unilateral: boolean;
      place: 'tonal' | 'off-tonal';
      sides: 'together' | 'alternating' | 'one-side';
      tracking: 'reps' | 'time';
    }>;
    const exercises = catalog.map((e) => ({ ...e, catalogKey: e.key }));

    const benchAlts = suggestTonalAlternatives('Bench Press (Dumbbell)', exercises, 4);
    expect(benchAlts.some((e) => e.name === 'Bench Press')).toBe(true);
    expect(benchAlts.some((e) => e.name === 'Barbell Bench Press')).toBe(true);

    const shoulderAlts = suggestTonalAlternatives('Shoulder Press (Dumbbell)', exercises, 4);
    expect(shoulderAlts.some((e) => /Overhead Press/i.test(e.name))).toBe(true);

    const tricepAlts = suggestTonalAlternatives('Triceps Rope Pushdown', exercises, 4);
    expect(tricepAlts.some((e) => /Tricep/i.test(e.name) && e.accessory === 'ROPE')).toBe(true);

    const hammerAlts = suggestTonalAlternatives('Cross Body Hammer Curl', exercises, 4);
    expect(hammerAlts.some((e) => e.name === 'Hammer Curl')).toBe(true);

    // Inherited Object prototype keys like "constructor" must not crash synonym lookup
    expect(() => suggestTonalAlternatives('Constructor Curl', exercises, 4)).not.toThrow();

    // Changing destination exercise preserves Hevy's source weightMode unless user explicitly flips it
    expect(
      suggestedWeightModeForSwonalExercise(
        { accessory: 'BAR', sides: 'together', unilateral: false, place: 'tonal' },
        'per_arm'
      )
    ).toBe('per_arm');
    expect(
      suggestedWeightModeForSwonalExercise(
        { accessory: 'ROPE', sides: 'together', unilateral: false, place: 'tonal' },
        'total'
      )
    ).toBe('total');

    // Client preview conversion matches server HevyWeightConverter exactly
    expect(clientHevyKgToSwonalLb(49.895220037920375, 'per_arm', false)).toBe(110);
    expect(clientHevyKgToSwonalLb(49.895220037920375, 'total', false)).toBe(55);
    expect(clientHevyKgToSwonalLb(1.13398, 'per_arm', true)).toBe(2.5);
    expect(clientHevyKgToSwonalLb(1.13398, 'per_arm', false)).toBe(5);
    expect(clientRawHevyLb(49.895220037920375)).toBe(110);
  });
});
