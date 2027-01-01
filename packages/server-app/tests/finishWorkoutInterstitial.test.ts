import express from 'express';
import http from 'http';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('../src/server/services/nostrFriendsService', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../src/server/services/nostrFriendsService')>();
  return { ...actual, publishWorkout: vi.fn(async () => undefined) };
});

import { DEFAULT_USERS } from '../prisma/seed';
import { resolveResumedWorkoutPlan } from '../src/client/src/hooks/useSwonalState';
import type { Exercise } from '../src/client/src/types';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { homeAssistantBus } from '../src/server/integrations/homeAssistantBus';
import { createApiRouter } from '../src/server/routes/apiRoutes';
import { publishWorkout } from '../src/server/services/nostrFriendsService';
import { sessionCoordinator } from '../src/server/services/sessionState';

describe('Finish workout interstitial (Save / Resume Later / Discard)', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const userId = DEFAULT_USERS.USER_ONE_ID;
  let exerciseId: string;
  let templateId: string;
  const sessionIds: string[] = [];
  const publishSessionEvent = vi.spyOn(homeAssistantBus, 'publishSessionEvent');

  async function startSession(tplId?: string): Promise<string> {
    const res = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, ...(tplId ? { templateId: tplId } : {}) }),
    });
    expect(res.status).toBe(201);
    const s = (await res.json()) as { id: string };
    sessionIds.push(s.id);
    return s.id;
  }

  async function logSet(sessionId: string, weightLb = 40, repsCompleted = 10) {
    const res = await fetch(`${baseUrl}/api/sessions/${sessionId}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId,
        exerciseId,
        setNumber: 1,
        mode: 'standard',
        modifierPct: 0,
        weightLb,
        repsCompleted,
      }),
    });
    expect(res.status).toBe(201);
  }

  function completedEvents() {
    return publishSessionEvent.mock.calls.filter(([event]) => event === 'workout_completed');
  }

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;

    const ex = await prisma.exercise.findFirst({ where: { deletedAt: null }, select: { id: true } });
    expect(ex).not.toBeNull();
    exerciseId = ex!.id;

    const tpl = await prisma.workoutTemplate.create({
      data: {
        userId,
        name: 'Interstitial Test Routine',
        blocksJson: JSON.stringify([
          {
            blockType: 'STRAIGHT_SET',
            restSeconds: 60,
            items: [{ exerciseId, sets: 4, targetReps: 10, mode: 'standard', modifierPct: 0, targetWeightLb: 40 }],
          },
        ]),
      },
    });
    templateId = tpl.id;
  });

  beforeEach(() => {
    sessionCoordinator.setActiveUser(userId);
    sessionCoordinator.setActiveSession(null, null);
    sessionCoordinator.setPausedWorkout(null);
    publishSessionEvent.mockClear();
    vi.mocked(publishWorkout).mockClear();
  });

  afterAll(async () => {
    sessionCoordinator.setActiveSession(null, null);
    sessionCoordinator.setPausedWorkout(null);
    await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds } } });
    if (templateId) {
      await prisma.workoutTemplate.deleteMany({ where: { id: templateId } });
    }
    await srv.close();
    await prisma.$disconnect();
  });

  it('Save Workout completes the session, clears active state, and publishes completion', async () => {
    const id = await startSession(templateId);
    await logSet(id, 45, 8);

    const res = await fetch(`${baseUrl}/api/sessions/${id}/complete`, { method: 'POST' });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { id: string; completedAt: string | null; setLogs: unknown[] };
    expect(body.id).toBe(id);
    expect(body.completedAt).not.toBeNull();
    expect(body.setLogs).toHaveLength(1);
    expect(sessionCoordinator.getState().activeSessionId).toBeNull();
    expect(completedEvents()).toHaveLength(1);
  });

  it('Resume Later pauses the session with progress and Resume restores it at the exact step', async () => {
    const id = await startSession(templateId);
    await logSet(id, 50, 10);

    const pauseRes = await fetch(`${baseUrl}/api/sessions/${id}/pause`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ stepIndex: 2, exerciseId }),
    });
    expect(pauseRes.status).toBe(200);
    const pauseBody = (await pauseRes.json()) as {
      session: { id: string; pausedAt: string | null; pausedStepIndex: number | null; completedAt: string | null };
      pausedWorkout: {
        sessionId: string;
        templateId: string | null;
        templateName: string | null;
        stepIndex: number | null;
        totalSteps: number | null;
        setsLogged: number;
      } | null;
    };
    expect(pauseBody.session.pausedAt).not.toBeNull();
    expect(pauseBody.session.pausedStepIndex).toBe(2);
    expect(pauseBody.session.completedAt).toBeNull();
    expect(pauseBody.pausedWorkout?.sessionId).toBe(id);
    expect(pauseBody.pausedWorkout?.stepIndex).toBe(2);
    expect(pauseBody.pausedWorkout?.totalSteps).toBe(4);
    expect(pauseBody.pausedWorkout?.setsLogged).toBe(1);
    expect(sessionCoordinator.getState().activeSessionId).toBeNull();
    expect(sessionCoordinator.getState().pausedWorkout?.sessionId).toBe(id);
    expect(completedEvents()).toHaveLength(0);

    // /api/state exposes the paused workout banner payload
    const stateRes = await fetch(`${baseUrl}/api/state`);
    expect(stateRes.status).toBe(200);
    const stateBody = (await stateRes.json()) as {
      sessionState: { activeSessionId: string | null; pausedWorkout: { sessionId: string; stepIndex: number } | null };
    };
    expect(stateBody.sessionState.activeSessionId).toBeNull();
    expect(stateBody.sessionState.pausedWorkout?.sessionId).toBe(id);
    expect(stateBody.sessionState.pausedWorkout?.stepIndex).toBe(2);

    // Resume restores the session at step 2 with logged sets intact
    const resumeRes = await fetch(`${baseUrl}/api/sessions/${id}/resume`, { method: 'POST' });
    expect(resumeRes.status).toBe(200);
    const resumeBody = (await resumeRes.json()) as {
      session: { id: string; pausedAt: string | null; setLogs: unknown[] };
      stepIndex: number | null;
      exerciseId: string | null;
      template: { id: string; name: string } | null;
    };
    expect(resumeBody.session.id).toBe(id);
    expect(resumeBody.session.pausedAt).toBeNull();
    expect(resumeBody.session.setLogs).toHaveLength(1);
    expect(resumeBody.stepIndex).toBe(2);
    expect(resumeBody.exerciseId).toBe(exerciseId);
    expect(resumeBody.template?.id).toBe(templateId);
    expect(sessionCoordinator.getState().activeSessionId).toBe(id);
    expect(sessionCoordinator.getState().pausedWorkout).toBeNull();
  });

  it('Discard Workout soft-deletes the session and its sets without polluting history or firing completion', async () => {
    const id = await startSession(templateId);
    await logSet(id, 95, 12);

    const discardRes = await fetch(`${baseUrl}/api/sessions/${id}/discard`, { method: 'POST' });
    expect(discardRes.status).toBe(200);
    const discardBody = (await discardRes.json()) as { discarded: boolean; sessionId: string };
    expect(discardBody.discarded).toBe(true);
    expect(discardBody.sessionId).toBe(id);
    expect(sessionCoordinator.getState().activeSessionId).toBeNull();
    expect(sessionCoordinator.getState().pausedWorkout).toBeNull();
    expect(completedEvents()).toHaveLength(0);

    // Soft-deleted in DB (both session and its set logs)
    const dbSession = await prisma.workoutSession.findUnique({
      where: { id },
      include: { setLogs: true },
    });
    expect(dbSession?.deletedAtMs).not.toBeNull();
    expect(dbSession?.setLogs.every((l) => l.deletedAtMs != null)).toBe(true);

    // Excluded from /api/sessions history
    const listRes = await fetch(`${baseUrl}/api/sessions?userId=${encodeURIComponent(userId)}`);
    expect(listRes.status).toBe(200);
    const list = (await listRes.json()) as Array<{ id: string }>;
    expect(list.some((s) => s.id === id)).toBe(false);
  });

  it('refuses pause, resume, and discard with 409 for an already-completed workout without mutating state', async () => {
    const id = await startSession(templateId);
    await logSet(id, 80, 10);
    const completeRes = await fetch(`${baseUrl}/api/sessions/${id}/complete`, { method: 'POST' });
    expect(completeRes.status).toBe(200);

    const pauseRes = await fetch(`${baseUrl}/api/sessions/${id}/pause`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ stepIndex: 1, exerciseId }),
    });
    expect(pauseRes.status).toBe(409);

    const resumeRes = await fetch(`${baseUrl}/api/sessions/${id}/resume`, { method: 'POST' });
    expect(resumeRes.status).toBe(409);
    expect(sessionCoordinator.getState().activeSessionId).toBeNull();

    const discardRes = await fetch(`${baseUrl}/api/sessions/${id}/discard`, { method: 'POST' });
    expect(discardRes.status).toBe(409);

    const dbSession = await prisma.workoutSession.findUnique({
      where: { id },
      include: { setLogs: true },
    });
    expect(dbSession?.completedAt).not.toBeNull();
    expect(dbSession?.deletedAtMs).toBeNull();
    expect(dbSession?.setLogs).toHaveLength(1);
    expect(dbSession?.setLogs.every((l) => l.deletedAtMs === null)).toBe(true);
  });

  it('discard disengages resistance when discarding the active session', async () => {
    const disableResistance = vi.fn(async () => true);
    const app = express();
    app.use(express.json());
    app.use(
      '/api',
      createApiRouter({
        getTelemetry: () => ({
          weight_enabled: false,
          target_weight_lb: 0,
          actual_weight_lb: 0,
          mode: 'standard',
          modifier_pct: 0,
          reps: 0,
          left_cable_pos: 0,
          right_cable_pos: 0,
          left_cable_vel: 0,
          right_cable_vel: 0,
          connected: true,
          hardware_ready: true,
          state: 'IDLE_WEIGHT_OFF',
          fault_reason: null,
          bar_tilt_deg: 0,
          accessory: 'HANDLES',
        }),
        getDaemonStatus: () => ({ connected: true, lastFrameAgeMs: 10 }),
        broadcastToClients: vi.fn(),
        disableResistance,
      })
    );
    const localServer = http.createServer(app);
    await new Promise<void>((resolve) => localServer.listen(0, '127.0.0.1', resolve));
    const addr = localServer.address() as { port: number };
    const localBase = `http://127.0.0.1:${addr.port}`;
    try {
      const id = await startSession(templateId);
      sessionCoordinator.setActiveSession(id, exerciseId);
      sessionCoordinator.setRestTimer(Date.now() + 60_000);

      const discardRes = await fetch(`${localBase}/api/sessions/${id}/discard`, { method: 'POST' });
      expect(discardRes.status).toBe(200);
      expect(disableResistance).toHaveBeenCalledTimes(1);
      expect(sessionCoordinator.getState().activeSessionId).toBeNull();
      expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
    } finally {
      await new Promise<void>((resolve) => localServer.close(() => resolve()));
    }
  });

  it('one-side lookup preserves Side 1 and Side 2 step index on resume', () => {
    const exercises = [
      { id: 'ex-uni', name: 'One-Arm Row', muscleGroup: 'Back', accessory: 'HANDLES', unilateral: true, sides: 'one-side' },
      { id: 'ex-bi', name: 'Bench Press', muscleGroup: 'Chest', accessory: 'BAR', unilateral: false, sides: 'together' },
    ] as Exercise[];
    const template = {
      name: 'Unilateral Day',
      blocks: [
        {
          blockType: 'STRAIGHT_SET' as const,
          restSeconds: 60,
          items: [{ exerciseId: 'ex-uni', sets: 2, targetReps: 10, mode: 'standard' as const, modifierPct: 0, targetWeightLb: 25 }],
        },
      ],
    };
    // Resuming at stepIndex 3 (Set 2, Side 2) stays on step 3 instead of clamping to 1
    const plan = resolveResumedWorkoutPlan(template, 3, 'ex-uni', exercises);
    expect(plan.steps).toHaveLength(4);
    expect(plan.steps.map((s) => s.side)).toEqual([1, 2, 1, 2]);
    expect(plan.clampedIdx).toBe(3);
    expect(plan.step?.side).toBe(2);
    expect(plan.resumeExerciseId).toBe('ex-uni');
  });
});
