import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { sessionCoordinator } from '../src/server/services/sessionState';

// A web client whose workout start got no answer adopts the active session only if it carries the token its own
// POST /sessions sent (reconcileUnansweredTransition, motorCommands.test.ts): the server keeps that token with the
// active session in memory and reports it in GET /state.
describe('a workout start token kept with the active session', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const sessionIds: string[] = [];

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    sessionCoordinator.setActiveSession(null, null);
    if (sessionIds.length > 0) {
      await prisma.setLog.deleteMany({ where: { sessionId: { in: sessionIds } } }).catch(() => {});
      await prisma.workoutSession.deleteMany({ where: { id: { in: sessionIds } } }).catch(() => {});
    }
    await srv.close();
    await prisma.$disconnect();
  });

  async function startSession(body: Record<string, unknown>): Promise<string> {
    const res = await fetch(`${baseUrl}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID, ...body }),
    });
    expect(res.status).toBe(201);
    const session = (await res.json()) as { id: string };
    sessionIds.push(session.id);
    return session.id;
  }

  async function state(): Promise<{ activeStartToken?: unknown; sessionState: { activeSessionId: string | null } }> {
    const res = await fetch(`${baseUrl}/api/state`);
    expect(res.status).toBe(200);
    return res.json();
  }

  it("reports the token of the start that made the active session, and none once another start (with none) replaces it", async () => {
    const mine = await startSession({ startToken: 'tok-web-1' });
    let now = await state();
    expect(now.sessionState.activeSessionId).toBe(mine);
    expect(now.activeStartToken).toBe('tok-web-1');

    // Another client (the kiosk, or an older web build) starts a session with no token: nothing to match.
    const theirs = await startSession({});
    now = await state();
    expect(now.sessionState.activeSessionId).toBe(theirs);
    expect(now.activeStartToken).toBeNull();

    // Another web client's start carries its own token, never this one's.
    const other = await startSession({ startToken: 'tok-web-2' });
    now = await state();
    expect(now.sessionState.activeSessionId).toBe(other);
    expect(now.activeStartToken).toBe('tok-web-2');
  });

  it('clears the token once the session is completed', async () => {
    const id = await startSession({ startToken: 'tok-web-3' });
    expect((await state()).activeStartToken).toBe('tok-web-3');
    const res = await fetch(`${baseUrl}/api/sessions/${id}/complete`, { method: 'POST' });
    expect(res.status).toBe(200);
    const now = await state();
    expect(now.sessionState.activeSessionId).toBeNull();
    expect(now.activeStartToken).toBeNull();
  });

  it('keeps the token only with the session it came with', () => {
    sessionCoordinator.setActiveSession('s-a', undefined, 'tok-a');
    expect(sessionCoordinator.getActiveStartToken()).toBe('tok-a');
    sessionCoordinator.setActiveSession('s-b');
    expect(sessionCoordinator.getActiveStartToken()).toBeNull();
    sessionCoordinator.setActiveSession(null, null, 'tok-x');
    expect(sessionCoordinator.getActiveStartToken()).toBeNull();
  });
});
