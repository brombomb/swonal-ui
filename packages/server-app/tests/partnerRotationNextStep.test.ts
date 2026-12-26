import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import express from 'express';
import fs from 'fs';
import os from 'os';
import path from 'path';
import type { AddressInfo } from 'net';
import type { Server } from 'http';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { sessionCoordinator } from '../src/server/services/sessionState';
import { workingMaxWeightLb } from '../src/server/services/historyEdits';
import { rotationWeightHold } from '../src/server/services/rotationWeight';
import { invalidateRuntimeSettingsCache, setExperimentalModesEnabled } from '../src/server/services/runtimeSettings';
import { noteDaemonHealth, setMotorMaxPerCableLbForTest } from '../src/server/utils/units';

// The partner's best is read with the real lookup; a test can queue something to run as each of the next ones returns
// (another client's change during the rotation's await).
const lookupHooks: Array<() => void> = [];
/** Exercises whose lookup throws (a database error), as for a test that needs one to fail. */
const failingLookups = new Set<string>();
vi.mock('../src/server/services/historyEdits', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../src/server/services/historyEdits')>();
  return {
    ...actual,
    liveRecords: async (...args: Parameters<typeof actual.liveRecords>) => {
      // The preceding PR calculation reads the logging lifter's history with an excluded set.
      if (args[1] === DEFAULT_USERS.USER_TWO_ID && args[3] == null && args[2]?.some(id => failingLookups.has(id))) {
        throw new Error('program history lookup failed');
      }
      return actual.liveRecords(...args);
    },
    workingMaxWeightLb: async (...args: Parameters<typeof actual.workingMaxWeightLb>) => {
      const hook = lookupHooks.shift();
      if (failingLookups.has(args[2])) throw new Error('lookup failed');
      const result = await actual.workingMaxWeightLb(...args);
      hook?.();
      return result;
    },
  };
});

// A Work-In set logged through the server in a routine: the partner the log rotates to gets a load for the step
// they lift next (85% of their best on its exercise, else its prescribed weight), in its mode and %, sized so the
// mode's added load stays within 200 lb (the daemon refuses more, and the previous lifter's weight would stay on).
describe('Partner Work-In rotation weight for the routine step lifted next', () => {
  const sent: Array<Record<string, unknown>> = [];
  /** Whether the daemon link takes a message (false: no link, so nothing is sent). */
  let daemonLinked = true;
  const broadcasts: Array<Record<string, unknown>> = [];
  const createdSessions: string[] = [];
  let server: Server;
  let baseUrl = '';
  /** The logged step's exercise and two the partner has no record on, one of which gets a best below. */
  let loggedExerciseId = '';
  let nextExerciseId = '';
  let freshExerciseId = '';
  // The experimental-modes opt-in lives in the runtime settings file: a temporary one, off by default.
  const settingsFile = path.join(os.tmpdir(), `swonal-rotation-next-step-${process.pid}-${Date.now()}.json`);
  const prevSettingsFile = process.env.SWONAL_SETTINGS_FILE;

  beforeAll(async () => {
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    const app = express();
    app.use(express.json());
    app.use(
      '/api',
      createApiRouter({
        sendToDaemon: (msg) => {
          if (!daemonLinked) return false;
          sent.push(msg);
          return true;
        },
        broadcastToClients: (msg) => {
          broadcasts.push(msg as Record<string, unknown>);
        },
        isDaemonConnected: () => true,
      })
    );
    server = await new Promise<Server>((resolve) => {
      const s = app.listen(0, '127.0.0.1', () => resolve(s));
    });
    baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;

    const unrecorded: string[] = [];
    for (const ex of await prisma.exercise.findMany({ orderBy: { name: 'asc' } })) {
      if ((await workingMaxWeightLb(prisma, DEFAULT_USERS.USER_TWO_ID, ex.id)) == null) unrecorded.push(ex.id);
      if (unrecorded.length === 3) break;
    }
    expect(unrecorded).toHaveLength(3);
    [loggedExerciseId, nextExerciseId, freshExerciseId] = unrecorded;
    // Lifter two's best on the next step's exercise: 100 lb (85% = 85 lb).
    const own = await prisma.workoutSession.create({ data: { userId: DEFAULT_USERS.USER_TWO_ID } });
    createdSessions.push(own.id);
    await prisma.setLog.create({
      data: {
        sessionId: own.id,
        userId: DEFAULT_USERS.USER_TWO_ID,
        exerciseId: nextExerciseId,
        setNumber: 1,
        weightLb: 100,
        repsCompleted: 5,
        volumeLb: 500,
      },
    });
  });

  afterAll(async () => {
    sessionCoordinator.setPartnerMode(false);
    for (const id of createdSessions) {
      await prisma.workoutSession.delete({ where: { id } }).catch(() => {});
    }
    await new Promise<void>((resolve) => server.close(() => resolve()));
    await prisma.$disconnect();
    if (prevSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = prevSettingsFile;
    invalidateRuntimeSettingsCache();
    fs.rmSync(settingsFile, { force: true });
  });

  beforeEach(() => {
    rotationWeightHold.unsentRotation();
    // These scenarios were written for the 200 lb per-cable range before per-model limits; the last test below
    // checks the real one (a Tonal 1's 100 lb until the daemon's /health says otherwise).
    setMotorMaxPerCableLbForTest(200);
  });

  afterAll(() => {
    noteDaemonHealth({});
  });

  /** Lifter one logs [body] into their session with Work-In on; returns the response status and body. */
  async function logSet(body: Record<string, unknown>) {
    const sessResp = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
    });
    expect(sessResp.status).toBe(201);
    const session = (await sessResp.json()) as { id: string };
    createdSessions.push(session.id);
    sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);
    sessionCoordinator.setActiveUser(DEFAULT_USERS.USER_ONE_ID);
    sent.length = 0;
    broadcasts.length = 0;
    const resp = await fetch(`${baseUrl}/api/sessions/${session.id}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId: DEFAULT_USERS.USER_ONE_ID,
        exerciseId: loggedExerciseId,
        setNumber: 1,
        weightLb: 60,
        repsCompleted: 10,
        restSeconds: 0,
        ...body,
      }),
    });
    const json = (await resp.json()) as Record<string, unknown>;
    return { status: resp.status, body: json, sessionId: session.id };
  }

  const rotationWeights = () => sent.filter((m) => m.type === 'set_weight');
  const rotatedBroadcast = () => broadcasts.find((m) => m.type === 'partner_rotated');

  it("loads 85% of the partner's best on the next step's exercise, in that step's mode and %", async () => {
    const { status, body } = await logSet({
      mode: 'chains',
      modifierPct: 25,
      nextStep: { exerciseId: nextExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 40, targetReps: 8 },
    });
    expect(status).toBe(201);
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 85, profile: 'standard', modifier_pct: 0, require_disengaged: true },
    ]);
    expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 85 });
    expect(rotatedBroadcast()).toEqual({
      type: 'partner_rotated',
      userId: DEFAULT_USERS.USER_TWO_ID,
      targetWeightLb: 85,
      exerciseId: nextExerciseId,
    });
  });

  it("loads the next step's prescribed weight when the partner has no best on its exercise", async () => {
    await logSet({
      nextStep: { exerciseId: freshExerciseId, mode: 'eccentric', modifierPct: 30, targetWeightLb: 47.5, targetReps: 8 },
    });
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 47.5, profile: 'eccentric', modifier_pct: 30, require_disengaged: true },
    ]);
    expect(rotatedBroadcast()?.exerciseId).toBe(freshExerciseId);
  });

  it("loads only the motor's lowest weight, in standard, for a next step done off the Tonal", async () => {
    await prisma.exercise.update({ where: { id: nextExerciseId }, data: { place: 'off-tonal' } });
    try {
      const { body } = await logSet({
        nextStep: { exerciseId: nextExerciseId, mode: 'eccentric', modifierPct: 30, targetWeightLb: 40, targetReps: 8 },
      });
      // Not 85% of the partner's 100 lb best (a dumbbell weight): nothing for the cables.
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 5 });
    } finally {
      await prisma.exercise.update({ where: { id: nextExerciseId }, data: { place: null } });
    }
  });

  it("loads only the motor's lowest weight for an off-Tonal next step in an experimental mode, opted in or not", async () => {
    await prisma.exercise.update({ where: { id: nextExerciseId }, data: { place: 'off-tonal' } });
    const nextStep = { exerciseId: nextExerciseId, mode: 'bell_eccentric', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    try {
      // Opted out: the step's mode is never sent (an off-Tonal step goes out in standard), so it is still the step the
      // partner lifts next, not the logged set's 60 lb.
      const { body } = await logSet({ nextStep });
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 5 });
      expect(rotatedBroadcast()?.exerciseId).toBe(nextExerciseId);
      setExperimentalModesEnabled(true);
      try {
        await logSet({ nextStep });
        expect(rotationWeights()).toEqual([
          { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
        ]);
        expect(rotatedBroadcast()?.exerciseId).toBe(nextExerciseId);
      } finally {
        setExperimentalModesEnabled(false);
      }
    } finally {
      await prisma.exercise.update({ where: { id: nextExerciseId }, data: { place: null } });
    }
  });

  it("loads only the motor's lowest weight after a set logged off the Tonal (its weight is a dumbbell's)", async () => {
    await prisma.exercise.update({ where: { id: loggedExerciseId }, data: { place: 'off-tonal' } });
    try {
      await logSet({ weightLb: 60 });
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
    } finally {
      await prisma.exercise.update({ where: { id: loggedExerciseId }, data: { place: null } });
    }
  });

  it("loads only the motor's lowest weight for an off-Tonal next step even when the partner's best can't be read", async () => {
    await prisma.exercise.update({ where: { id: nextExerciseId }, data: { place: 'off-tonal' } });
    failingLookups.add(nextExerciseId);
    try {
      const { body } = await logSet({
        nextStep: { exerciseId: nextExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 40, targetReps: 8 },
      });
      // Never the logged set's 60 lb under the off-Tonal step: its best isn't needed, so it isn't looked up.
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 5 });
      expect(rotatedBroadcast()?.exerciseId).toBe(nextExerciseId);
    } finally {
      failingLookups.clear();
      await prisma.exercise.update({ where: { id: nextExerciseId }, data: { place: null } });
    }
  });

  it("loads only the motor's lowest weight for a next step whose place can't be read (it may be done off the Tonal)", async () => {
    const findUnique = prisma.exercise.findUnique.bind(prisma.exercise);
    const spy = vi.spyOn(prisma.exercise, 'findUnique').mockImplementation(((args: { where: { id?: string } }) => {
      if (args.where.id === nextExerciseId) throw new Error('place lookup failed');
      return findUnique(args as Parameters<typeof findUnique>[0]);
    }) as unknown as typeof prisma.exercise.findUnique);
    try {
      const { body } = await logSet({
        nextStep: { exerciseId: nextExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 40, targetReps: 8 },
      });
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 5 });
      expect(rotatedBroadcast()?.exerciseId).toBe(nextExerciseId);
    } finally {
      spy.mockRestore();
    }
  });

  // CodeRabbit (#339): in a Free Lift, or with the same exercise next, the unread place is the logged exercise's own.
  it.each([
    ['with no next step', false],
    ['with the same exercise next', true],
  ])("loads only the motor's lowest weight when the logged exercise's place can't be read, %s", async (_label, sameNext) => {
    const findUnique = prisma.exercise.findUnique.bind(prisma.exercise);
    const spy = vi.spyOn(prisma.exercise, 'findUnique').mockImplementation(((args: { where: { id?: string }; select?: { place?: boolean } }) => {
      if (args.where.id === loggedExerciseId && args.select?.place) throw new Error('place lookup failed');
      return findUnique(args as Parameters<typeof findUnique>[0]);
    }) as unknown as typeof prisma.exercise.findUnique);
    try {
      const { status, body } = await logSet(
        sameNext
          ? { nextStep: { exerciseId: loggedExerciseId, mode: 'eccentric', modifierPct: 30, targetWeightLb: 40, targetReps: 8 } }
          : {}
      );
      expect(status).toBe(201);
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 5 });
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      spy.mockRestore();
    }
  });

  it("keeps the next step's weight and trims its mode's %, so base plus added load stays within 200 lb", async () => {
    await logSet({
      nextStep: { exerciseId: freshExerciseId, mode: 'chains', modifierPct: 50, targetWeightLb: 180, targetReps: 5 },
    });
    // 180 x 1.5 = 270 lb: the base stays 180 and the % is trimmed to 11 (180 x 1.11 = 199.8).
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 180, profile: 'chains', modifier_pct: 11, require_disengaged: true },
    ]);
  });

  it("sizes the rotation within a Tonal 1's 100 lb per cable until the daemon's /health says more", async () => {
    noteDaemonHealth({});
    await logSet({ mode: 'eccentric', modifierPct: 80, weightLb: 190 });
    // The base 190 is capped at 100, and Eccentric's 60% trimmed to 0 so the peak stays within 100.
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 100, profile: 'eccentric', modifier_pct: 0, require_disengaged: true },
    ]);
    // 70 lb at 60%: the base is kept and the % trimmed to 42 (70 x 1.42 = 99.4).
    await logSet({ mode: 'eccentric', modifierPct: 60, weightLb: 70 });
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 70, profile: 'eccentric', modifier_pct: 42, require_disengaged: true },
    ]);
    // A Tonal 2's 125: 100 lb keeps 25% (100 x 1.25 = 125).
    noteDaemonHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125, machine_model: 'tonal2' });
    await logSet({ mode: 'eccentric', modifierPct: 60, weightLb: 100 });
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 100, profile: 'eccentric', modifier_pct: 25, require_disengaged: true },
    ]);
  });

  it("sizes the logged step's weight for its mode too, and sends the % the mode uses", async () => {
    // No next step (Free Lift, or the routine's last step): the logged set's weight, mode and % as before.
    await logSet({ mode: 'eccentric', modifierPct: 80, weightLb: 190 });
    // Eccentric uses at most 60%: 190 x 1.6 = 304 lb, so the base stays 190 and the % is trimmed to 5 (190 x 1.05 = 199.5).
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 190, profile: 'eccentric', modifier_pct: 5, require_disengaged: true },
    ]);
    expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
  });

  it("sizes a combined mode's weight and % by its weight mode (chains+burnout as Chains)", async () => {
    await logSet({
      nextStep: { exerciseId: freshExerciseId, mode: 'chains+burnout', modifierPct: 50, targetWeightLb: 180, targetReps: 5 },
    });
    // As Chains: 180 x 1.5 = 270 lb, so 180 is kept and sent at 11% (180 x 1.11 = 199.8).
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 180, profile: 'chains+burnout', modifier_pct: 11, require_disengaged: true },
    ]);

    // A logged combined set with no next step: as Smart Flex, at most 60%, trimmed to 5 (190 x 1.05 = 199.5).
    await logSet({ mode: 'smart_flex+spotter', modifierPct: 80, weightLb: 190 });
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 190, profile: 'smart_flex+spotter', modifier_pct: 5, require_disengaged: true },
    ]);
  });

  it("keeps the logged step's weight when the next step is the same exercise in the same mode and effective %", async () => {
    // Standard uses no %: 20% logged and 0% next are the same load.
    await logSet({
      mode: 'standard',
      modifierPct: 20,
      nextStep: { exerciseId: loggedExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 120, targetReps: 8 },
    });
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 60, profile: 'standard', modifier_pct: 0, require_disengaged: true },
    ]);
    expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
  });

  it("keeps the next exercise's light load even when its source label is too long", async () => {
    const { status } = await logSet({
      weightLb: 80,
      nextStep: { exerciseId: freshExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 5, sourceSet: 'x'.repeat(161) },
    });
    expect(status).toBe(201);
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
    ]);
    expect(rotatedBroadcast()?.exerciseId).toBe(freshExerciseId);
  });

  it.each([0, 101, '50'])('refuses invalid program load %s before writing or rotating', async programLoadPct => {
    const { status, sessionId } = await logSet({
      weightLb: 80,
      nextStep: { exerciseId: freshExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 5, programLoadPct },
    });
    expect(status).toBe(400);
    expect(await prisma.setLog.count({ where: { sessionId } })).toBe(0);
    expect(sessionCoordinator.getState().activeUserId).toBe(DEFAULT_USERS.USER_ONE_ID);
    expect(rotatedBroadcast()).toBeUndefined();
    expect(sent).toEqual([]);
  });

  it("ignores a malformed next step (an older or broken client's): the set is saved and the logged step's load sized", async () => {
    const { status, body } = await logSet({
      mode: 'eccentric',
      modifierPct: 80,
      weightLb: 190,
      nextStep: { exerciseId: 'not-a-uuid', mode: 'standard', modifierPct: 0, targetWeightLb: 40, targetReps: 8 },
    });
    expect(status).toBe(201);
    expect((body.setLog as { exerciseId?: string }).exerciseId).toBe(loggedExerciseId);
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 190, profile: 'eccentric', modifier_pct: 5, require_disengaged: true },
    ]);
  });

  it("ignores a logged set's AUTO step (a kiosk's memory; server-app has no Auto-Adjust): saved, the rotation as without it", async () => {
    const { status, body } = await logSet({
      mode: 'eccentric',
      modifierPct: 80,
      weightLb: 190,
      autoStep: { targetReps: 10, mode: 'eccentric', modifierPct: 80 },
    });
    expect(status).toBe(201);
    expect((body.setLog as { exerciseId?: string }).exerciseId).toBe(loggedExerciseId);
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 190, profile: 'eccentric', modifier_pct: 5, require_disengaged: true },
    ]);
  });

  it("loads an experimental next step only once the owner has opted in, as a client's set_weight", async () => {
    const nextStep = { exerciseId: nextExerciseId, mode: 'perturbation', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    // Opted out: the daemon would refuse it, so the partner gets the logged set's load, as with no next step.
    await logSet({ nextStep });
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 60, profile: 'standard', modifier_pct: 0, require_disengaged: true },
    ]);
    expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    setExperimentalModesEnabled(true);
    try {
      await logSet({ nextStep });
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 85, profile: 'perturbation', modifier_pct: 20, require_disengaged: true },
      ]);
      expect(rotatedBroadcast()?.exerciseId).toBe(nextExerciseId);
    } finally {
      setExperimentalModesEnabled(false);
    }
  });

  it("loads the logged set's load if the owner turns experimental modes off during the partner lookup", async () => {
    const nextStep = { exerciseId: nextExerciseId, mode: 'perturbation', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    setExperimentalModesEnabled(true);
    try {
      // Opted in as the rotation picks the next step; opted out before its weight goes (the daemon would refuse it).
      lookupHooks.push(() => setExperimentalModesEnabled(false));
      await logSet({ nextStep });
      expect(lookupHooks).toEqual([]);
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 60, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      lookupHooks.length = 0;
      setExperimentalModesEnabled(false);
    }
  });

  it("loads the logged set's load if the owner opts in and then out again during the partner lookups", async () => {
    const nextStep = { exerciseId: nextExerciseId, mode: 'perturbation', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    // Opted out as the rotation begins; opted in during the first lookup, so the next step is chosen again; opted
    // out again during the next one, before its weight goes (the daemon would refuse perturbation).
    lookupHooks.push(
      () => setExperimentalModesEnabled(true),
      () => setExperimentalModesEnabled(false)
    );
    try {
      await logSet({ nextStep });
      expect(lookupHooks).toEqual([]);
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 60, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      lookupHooks.length = 0;
      setExperimentalModesEnabled(false);
    }
  });

  it("names the logged exercise when a client's weight during the lookup means no load for the next step", async () => {
    const nextStep = { exerciseId: nextExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 40, targetReps: 8 };
    // A client's set_weight reaches the daemon while the partner's best is read: theirs is newer.
    lookupHooks.push(() => rotationWeightHold.otherSetWeightSent());
    try {
      const { body } = await logSet({ nextStep });
      expect(rotationWeights()).toEqual([]);
      expect(body.partnerRotation).toBeNull();
      expect(body.partnerRotationSuperseded).toBe(true);
      // Still announced for the partner, for the logged exercise: no load was made for the next step's.
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      lookupHooks.length = 0;
    }
  });

  it.each([
    ['opted out', false],
    ['opted in', true],
  ])("loads the logged set's load when an experimental next step's lookup fails (%s)", async (_label, optedIn) => {
    const nextStep = { exerciseId: nextExerciseId, mode: 'perturbation', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    setExperimentalModesEnabled(optedIn);
    failingLookups.add(nextExerciseId);
    try {
      // The set is saved and the partner gets the logged set's load: the failed lookup was for a step not loaded.
      const { status } = await logSet({ nextStep });
      expect(status).toBe(201);
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 60, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      failingLookups.clear();
      setExperimentalModesEnabled(false);
    }
  });

  const setLogged = () => broadcasts.find((m) => m.type === 'set_logged');
  // A function: the exercise ids are only known once beforeAll has run.
  const standardNextStep = () => ({ exerciseId: nextExerciseId, mode: 'standard', modifierPct: 0, targetWeightLb: 40, targetReps: 8 });

  it('keeps the prescribed exercise at 5 lb if its partner history lookup fails', async () => {
    failingLookups.add(nextExerciseId);
    try {
      const { status, body, sessionId } = await logSet({ weightLb: 80,
        nextStep: { ...standardNextStep(), programLoadPct: 20, targetReps: 10 } });
      expect(status).toBe(201);
      expect(await prisma.setLog.count({ where: { sessionId } })).toBe(1);
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 5 });
      expect(rotatedBroadcast()?.exerciseId).toBe(nextExerciseId);
    } finally {
      failingLookups.clear();
    }
  });

  it("logs the set and loads the logged set's load when a standard next step's lookup fails", async () => {
    failingLookups.add(nextExerciseId);
    try {
      // The set is saved and the partner rotated before the lookup: the log still succeeds, so the client advances
      // (a failed log would leave it on the set, and a retry would save it twice).
      const { status, body } = await logSet({ nextStep: standardNextStep() });
      expect(status).toBe(201);
      expect(setLogged()).toBeDefined();
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 60, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 60 });
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      failingLookups.clear();
    }
  });

  it.each([
    ['for the next step and the logged set', true],
    ['for the logged set, with no next step', false],
  ])("logs the set and sends no weight when the partner's best can't be read %s", async (_label, withNextStep) => {
    failingLookups.add(nextExerciseId);
    failingLookups.add(loggedExerciseId);
    try {
      const { status, body } = await logSet(withNextStep ? { nextStep: standardNextStep() } : {});
      expect(status).toBe(201);
      expect(setLogged()).toBeDefined();
      expect(rotationWeights()).toEqual([]);
      // The rotation stands: the client loads no next step over the partner's turn.
      expect(body.partnerRotation).toBeNull();
      expect(body.partnerRotationSuperseded).toBe(true);
      expect(rotatedBroadcast()?.userId).toBe(DEFAULT_USERS.USER_TWO_ID);
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      failingLookups.clear();
    }
  });

  it("sends no weight when a next step's lookup fails and the logged set's experimental mode was opted out of meanwhile", async () => {
    setExperimentalModesEnabled(true);
    failingLookups.add(nextExerciseId);
    // The next step's lookup fails; as the logged set's returns, the owner has opted out.
    lookupHooks.push(() => {}, () => setExperimentalModesEnabled(false));
    try {
      const { status, body } = await logSet({ mode: 'perturbation', modifierPct: 20, nextStep: standardNextStep() });
      expect(status).toBe(201);
      expect(setLogged()).toBeDefined();
      expect(lookupHooks).toEqual([]);
      expect(rotationWeights()).toEqual([]);
      expect(body.partnerRotation).toBeNull();
      expect(body.partnerRotationSuperseded).toBe(true);
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      failingLookups.clear();
      lookupHooks.length = 0;
      setExperimentalModesEnabled(false);
    }
  });

  it('names the logged exercise when the daemon link closes during the lookup, so the next step gets no load', async () => {
    lookupHooks.push(() => rotationWeightHold.daemonDisconnected());
    try {
      const { body } = await logSet({ nextStep: standardNextStep() });
      expect(rotationWeights()).toEqual([]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 85 });
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      lookupHooks.length = 0;
    }
  });

  it("names the logged exercise when there's no daemon link to send the next step's load on", async () => {
    try {
      daemonLinked = false;
      const { status, body } = await logSet({ nextStep: standardNextStep() });
      expect(status).toBe(201);
      // The rotation's weight is still reported, as on main (nothing loads it), but announced for the logged exercise.
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 85 });
      expect(body.partnerRotationSuperseded).toBe(false);
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      daemonLinked = true;
    }
  });

  /** The daemon refuses the rotation weight (the weight is on), then reads the weight off: what the hold resends. */
  function resendAfterEngagedRefusal(beforeFrame: () => void = () => {}): Array<Record<string, unknown>> {
    expect(
      rotationWeightHold.onDaemonError(
        { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' },
        Date.now()
      )
    ).toBe(true);
    beforeFrame();
    const resent: Array<Record<string, unknown>> = [];
    rotationWeightHold.onDaemonTelemetry({ weight_enabled: false, link_lost: false }, Date.now(), (msg) => {
      resent.push(msg);
      return true;
    });
    return resent;
  }

  it("resends the logged set's load for a held experimental next step once the owner opts out", async () => {
    const nextStep = { exerciseId: nextExerciseId, mode: 'perturbation', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    setExperimentalModesEnabled(true);
    try {
      await logSet({ nextStep });
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 85, profile: 'perturbation', modifier_pct: 20, require_disengaged: true },
      ]);
      // Held while the weight is on; the owner opts out before it reads off (the daemon would refuse perturbation).
      expect(resendAfterEngagedRefusal(() => setExperimentalModesEnabled(false))).toEqual([
        { type: 'set_weight', weight_lb: 60, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
    } finally {
      setExperimentalModesEnabled(false);
    }
  });

  it('resends a held experimental next step as it is while the owner stays opted in', async () => {
    const nextStep = { exerciseId: nextExerciseId, mode: 'perturbation', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    setExperimentalModesEnabled(true);
    try {
      await logSet({ nextStep });
      expect(resendAfterEngagedRefusal()).toEqual([
        { type: 'set_weight', weight_lb: 85, profile: 'perturbation', modifier_pct: 20, require_disengaged: true },
      ]);
    } finally {
      setExperimentalModesEnabled(false);
    }
  });

  it('drops a held experimental weight with no other load once the owner opts out (an experimental logged set)', async () => {
    setExperimentalModesEnabled(true);
    try {
      // No next step: the logged set's own experimental load is the rotation's.
      await logSet({ mode: 'perturbation', modifierPct: 20 });
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 60, profile: 'perturbation', modifier_pct: 20, require_disengaged: true },
      ]);
      // Nothing the daemon would take: nothing is resent, and the hold is gone.
      expect(resendAfterEngagedRefusal(() => setExperimentalModesEnabled(false))).toEqual([]);
      expect(rotationWeightHold.isHolding()).toBe(false);
    } finally {
      setExperimentalModesEnabled(false);
    }
  });

  // CodeRabbit (#339 round 3): a set logged off the Tonal goes out at the lowest weight in standard whatever mode it was
  // logged in (rotationLoad), so the experimental gates must judge that, not the logged mode.
  it("loads the lowest weight when a next step's lookup fails after an off-Tonal set logged in an experimental mode, opted out", async () => {
    await prisma.exercise.update({ where: { id: loggedExerciseId }, data: { place: 'off-tonal' } });
    failingLookups.add(nextExerciseId);
    try {
      const { status, body } = await logSet({ mode: 'perturbation', modifierPct: 20, nextStep: standardNextStep() });
      expect(status).toBe(201);
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
      expect(body.partnerRotation).toEqual({ rotatedToUserId: DEFAULT_USERS.USER_TWO_ID, targetWeightLb: 5 });
      expect(rotatedBroadcast()?.exerciseId).toBe(loggedExerciseId);
    } finally {
      failingLookups.clear();
      await prisma.exercise.update({ where: { id: loggedExerciseId }, data: { place: null } });
    }
  });

  it("resends the lowest weight for a held experimental next step once the owner opts out, after an off-Tonal set", async () => {
    await prisma.exercise.update({ where: { id: loggedExerciseId }, data: { place: 'off-tonal' } });
    const nextStep = { exerciseId: nextExerciseId, mode: 'perturbation', modifierPct: 20, targetWeightLb: 40, targetReps: 8 };
    setExperimentalModesEnabled(true);
    try {
      // The off-Tonal set itself was logged in an experimental mode (an older client): its fallback still goes out.
      await logSet({ mode: 'perturbation', modifierPct: 20, nextStep });
      expect(rotationWeights()).toEqual([
        { type: 'set_weight', weight_lb: 85, profile: 'perturbation', modifier_pct: 20, require_disengaged: true },
      ]);
      expect(resendAfterEngagedRefusal(() => setExperimentalModesEnabled(false))).toEqual([
        { type: 'set_weight', weight_lb: 5, profile: 'standard', modifier_pct: 0, require_disengaged: true },
      ]);
    } finally {
      setExperimentalModesEnabled(false);
      await prisma.exercise.update({ where: { id: loggedExerciseId }, data: { place: null } });
    }
  });

  it("keeps a next step whose AUTO fields it doesn't use are odd (a long rep goal, a non-boolean flag)", async () => {
    await logSet({
      nextStep: { exerciseId: freshExerciseId, mode: 'eccentric', modifierPct: 30, targetWeightLb: 47.5, targetReps: 1200, autoWeight: 'yes' },
    });
    // server-app has no Auto-Adjust: an AUTO step's own weight, as for any lifter.
    expect(rotationWeights()).toEqual([
      { type: 'set_weight', weight_lb: 47.5, profile: 'eccentric', modifier_pct: 30, require_disengaged: true },
    ]);
  });
});
