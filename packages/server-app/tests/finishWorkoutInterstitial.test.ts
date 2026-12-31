import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('../src/server/services/nostrFriendsService', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../src/server/services/nostrFriendsService')>();
  return { ...actual, publishWorkout: vi.fn(async () => undefined) };
});

import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { homeAssistantBus } from '../src/server/integrations/homeAssistantBus';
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
});
