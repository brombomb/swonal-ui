import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

// The finish posts the workout to Nostr. Stand it in so the test can count the posts without a relay.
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

describe('Finishing a workout', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const userId = DEFAULT_USERS.USER_ONE_ID;
  const sessionIds: string[] = [];
  const publishSessionEvent = vi.spyOn(homeAssistantBus, 'publishSessionEvent');

  async function newSession(): Promise<string> {
    const res = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId }),
    });
    expect(res.status).toBe(201);
    const s = (await res.json()) as { id: string };
    sessionIds.push(s.id);
    return s.id;
  }

  function finish(sessionId: string) {
    return fetch(`${baseUrl}/api/sessions/${sessionId}/complete`, { method: 'POST' });
  }

  function completedEvents() {
    return publishSessionEvent.mock.calls.filter(([event]) => event === 'workout_completed');
  }

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  beforeEach(() => {
    publishSessionEvent.mockClear();
    vi.mocked(publishWorkout).mockClear();
  });

  afterAll(async () => {
    sessionCoordinator.setActiveSession(null, null);
    await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds } } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('a retried finish returns the session and posts the workout only once', async () => {
    const id = await newSession();

    const first = await finish(id);
    expect(first.status).toBe(200);
    const firstBody = (await first.json()) as { id: string; completedAt: string | null };
    expect(firstBody.completedAt).not.toBeNull();

    const second = await finish(id);
    expect(second.status).toBe(200);
    const secondBody = (await second.json()) as { id: string; completedAt: string | null };
    expect(secondBody.id).toBe(id);
    // The first finish time stands.
    expect(secondBody.completedAt).toBe(firstBody.completedAt);

    expect(completedEvents()).toHaveLength(1);
    expect(publishWorkout).toHaveBeenCalledTimes(1);
  });

  it('a finish whose read fails marks nothing, so its retry still posts the workout', async () => {
    const id = await newSession();
    // The delegate's own method, bound: Prisma's model delegates don't survive a spy's restore.
    const delegate = prisma.workoutSession;
    const original = delegate.findUniqueOrThrow.bind(delegate) as typeof delegate.findUniqueOrThrow;
    const read = vi.spyOn(delegate, 'findUniqueOrThrow').mockRejectedValueOnce(new Error('database busy'));
    try {
      expect((await finish(id)).status).toBe(500);
    } finally {
      read.mockImplementation(original);
    }
    expect((await prisma.workoutSession.findUnique({ where: { id } }))?.completedAt).toBeNull();

    expect((await finish(id)).status).toBe(200);
    expect(completedEvents()).toHaveLength(1);
    expect(publishWorkout).toHaveBeenCalledTimes(1);
  });

  it('a late finish of an old workout leaves the workout started since active', async () => {
    const oldId = await newSession();
    expect((await finish(oldId)).status).toBe(200);

    const newId = await newSession();
    expect(sessionCoordinator.getState().activeSessionId).toBe(newId);

    expect((await finish(oldId)).status).toBe(200);
    expect(sessionCoordinator.getState().activeSessionId).toBe(newId);
  });

  it('finishing an older unfinished workout leaves the workout started since active', async () => {
    const oldId = await newSession();
    const newId = await newSession();
    sessionCoordinator.setRestTimer(Date.now() + 60_000);

    expect((await finish(oldId)).status).toBe(200);
    expect(sessionCoordinator.getState().activeSessionId).toBe(newId);
    expect(sessionCoordinator.getState().restTimerEndsAt).not.toBeNull();
    sessionCoordinator.setRestTimer(null);
  });

  it('finishing the active workout that something else already marked finished still ends it', async () => {
    const id = await newSession();
    // A kiosk sync can mark the session finished without ending it here.
    await prisma.workoutSession.update({ where: { id }, data: { completedAt: new Date() } });
    sessionCoordinator.setRestTimer(Date.now() + 60_000);

    expect((await finish(id)).status).toBe(200);
    expect(sessionCoordinator.getState().activeSessionId).toBeNull();
    expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
    expect(completedEvents()).toHaveLength(0);
    expect(publishWorkout).not.toHaveBeenCalled();
  });

  it('two finishes sent together finish the workout once', async () => {
    const id = await newSession();

    const [a, b] = await Promise.all([finish(id), finish(id)]);
    expect(a.status).toBe(200);
    expect(b.status).toBe(200);

    expect(completedEvents()).toHaveLength(1);
    expect(publishWorkout).toHaveBeenCalledTimes(1);
  });
});
