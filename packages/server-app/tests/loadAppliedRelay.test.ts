import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, LOAD_ACK_ROUTE_MS, SwonalServerHandle } from '../src/server/index';
import { DEFAULT_USERS } from '../prisma/seed';
import { sessionCoordinator } from '../src/server/services/sessionState';

// The daemon answers a flagged set_weight / set_accessory that went to the motor with load_applied, naming the
// request the load named. The server forwards the load under an id of its own and sends the answer to the client whose
// load it was, naming that client's id, and to no one else: another browser would take it for its own delivery
// loading, even one that named the same id.
describe("the daemon's load_applied goes to the client whose load it answers", () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  const toDaemon: Array<Record<string, unknown>> = [];
  let srv: SwonalServerHandle;
  let a: WebSocket;
  let b: WebSocket;
  const gotA: Array<Record<string, unknown>> = [];
  const gotB: Array<Record<string, unknown>> = [];

  async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  async function open(got: Array<Record<string, unknown>>): Promise<WebSocket> {
    const ws = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    ws.on('message', (data) => got.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    return ws;
  }

  /** A fresh daemon frame reading the weight off, relayed to both clients: the server then forwards loads. */
  async function weightOff() {
    gotA.length = 0;
    daemonSocket!.send(
      JSON.stringify({ type: 'telemetry', weight_enabled: false, link_lost: false, timestamp: Date.now() })
    );
    await until('the frame relayed', () => gotA.some((m) => m.type === 'telemetry' && m.source === 'daemon'));
  }

  /**
   * Sends [message] from [client] and waits until the daemon got it: the first message captured since that is of its
   * type (a heartbeat or anything else the server sends the daemon meanwhile is passed over).
   */
  async function load(client: WebSocket, message: Record<string, unknown>) {
    await weightOff();
    const before = toDaemon.length;
    const forwarded = () => toDaemon.slice(before).find((m) => m.type === message.type);
    client.send(JSON.stringify(message));
    await until(`${String(message.type)} forwarded`, () => forwarded() !== undefined);
    return forwarded()!;
  }

  /** The daemon answers [request]; then a marker frame both clients get, so anything relayed has arrived. */
  async function answer(command: string, request: unknown) {
    gotA.length = 0;
    gotB.length = 0;
    daemonSocket!.send(JSON.stringify({ type: 'load_applied', command, request }));
    daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, marker: command }));
    await until(
      'the marker frame',
      () => gotA.some((m) => m.marker === command) && gotB.some((m) => m.marker === command)
    );
  }

  const appliedTo = (got: Array<Record<string, unknown>>) => got.filter((m) => m.type === 'load_applied');

  beforeAll(async () => {
    daemon = new WebSocketServer({ port: 0, host: '127.0.0.1' });
    await new Promise<void>((resolve) => daemon.on('listening', () => resolve()));
    daemon.on('connection', (socket) => {
      daemonSocket = socket;
      socket.on('message', (data) => toDaemon.push(JSON.parse(data.toString()) as Record<string, unknown>));
    });
    const daemonPort = (daemon.address() as AddressInfo).port;
    srv = await createSwonalServer({
      port: 0,
      daemonWsUrl: `ws://127.0.0.1:${daemonPort}`,
      daemonHttpUrl: 'http://127.0.0.1:9',
    });
    await until('the daemon link', () => daemonSocket !== null);
    a = await open(gotA);
    b = await open(gotB);
  });

  afterAll(async () => {
    a?.close();
    b?.close();
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  beforeEach(() => {
    toDaemon.length = 0;
  });

  it("forwards it under the server's own id and sends the answer to its sender only, once, naming its id", async () => {
    const weight = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-1' });
    expect(weight).toMatchObject({ type: 'set_weight', require_disengaged: true });
    expect(typeof weight.request).toBe('string');
    expect(weight.request).not.toBe('owed-a-1');
    expect(String(weight.request).length).toBeLessThanOrEqual(64);
    // An answer naming the client's own id isn't one the server forwarded: no one.
    await answer('set_weight', 'owed-a-1');
    expect([...appliedTo(gotA), ...appliedTo(gotB)]).toEqual([]);
    await answer('set_weight', weight.request);
    expect(appliedTo(gotA)).toEqual([{ type: 'load_applied', command: 'set_weight', request: 'owed-a-1' }]);
    expect(appliedTo(gotB)).toEqual([]);
    // Answered once: a second answer naming it goes to no one.
    await answer('set_weight', weight.request);
    expect(appliedTo(gotA)).toEqual([]);

    const pick = await load(b, {
      type: 'set_accessory',
      accessory: 'BAR',
      require_disengaged: true,
      request: 'owed-b-1',
    });
    expect(pick).toMatchObject({ type: 'set_accessory', accessory: 'BAR' });
    expect(pick.request).not.toBe(weight.request);
    await answer('set_accessory', pick.request);
    expect(appliedTo(gotB)).toEqual([{ type: 'load_applied', command: 'set_accessory', request: 'owed-b-1' }]);
    expect(appliedTo(gotA)).toEqual([]);
  });

  it('keeps two clients naming the same id apart: each gets only the answer to its own load', async () => {
    const fromA = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'same-1' });
    const fromB = await load(b, { type: 'set_weight', weight_lb: 70, require_disengaged: true, request: 'same-1' });
    expect(fromA.request).not.toBe(fromB.request);
    // B's answer first: A's route is still there, and B's never overwrote it.
    await answer('set_weight', fromB.request);
    expect(appliedTo(gotB)).toEqual([{ type: 'load_applied', command: 'set_weight', request: 'same-1' }]);
    expect(appliedTo(gotA)).toEqual([]);
    await answer('set_weight', fromA.request);
    expect(appliedTo(gotA)).toEqual([{ type: 'load_applied', command: 'set_weight', request: 'same-1' }]);
    expect(appliedTo(gotB)).toEqual([]);
  });

  it('sends an answer naming no request, or one no client named, to no one', async () => {
    await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true });
    await answer('set_weight', null);
    expect(appliedTo(gotA)).toEqual([]);
    expect(appliedTo(gotB)).toEqual([]);
    await answer('set_weight', 'not-forwarded');
    expect([...appliedTo(gotA), ...appliedTo(gotB)]).toEqual([]);
    // An unflagged load's request isn't routed: only a load the client flagged waits for an answer. The server sends
    // every set_weight to the daemon flagged, so the daemon answers this one: it goes with no request at all.
    const unflagged = await load(a, { type: 'set_weight', weight_lb: 60, request: 'owed-a-u' });
    expect(unflagged.require_disengaged).toBe(true);
    expect('request' in unflagged).toBe(false);
    await answer('set_weight', 'owed-a-u');
    expect([...appliedTo(gotA), ...appliedTo(gotB)]).toEqual([]);
    const pick = await load(a, { type: 'set_accessory', accessory: 'ROPE', request: 'owed-a-2' });
    expect('request' in pick).toBe(false);
    await answer('set_accessory', 'owed-a-2');
    expect(appliedTo(gotA)).toEqual([]);
    // Nor one longer than a request may be.
    const long = 'x'.repeat(65);
    const tooLong = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: long });
    expect('request' in tooLong).toBe(false);
    await answer('set_weight', long);
    expect(appliedTo(gotA)).toEqual([]);
  });

  it("never lets an unflagged load naming another client's routed id take that client's answer", async () => {
    const flagged = await load(b, { type: 'set_weight', weight_lb: 70, require_disengaged: true, request: 'owed-b-9' });
    // A names B's server id on an ordinary pick: it reaches the daemon with no request, so its answer names none.
    const pick = await load(a, { type: 'set_weight', weight_lb: 50, request: flagged.request });
    expect('request' in pick).toBe(false);
    await answer('set_weight', null);
    expect([...appliedTo(gotA), ...appliedTo(gotB)]).toEqual([]);
    // B's own load's answer still reaches B, once.
    await answer('set_weight', flagged.request);
    expect(appliedTo(gotB)).toEqual([{ type: 'load_applied', command: 'set_weight', request: 'owed-b-9' }]);
    expect(appliedTo(gotA)).toEqual([]);
  });

  it(`sends no answer coming more than ${LOAD_ACK_ROUTE_MS / 1000} s after its load went out`, async () => {
    const late = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-late' });
    const edge = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-edge' });
    const realNow = performance.now.bind(performance);
    const forwardedAt = realNow();
    const clock = vi.spyOn(performance, 'now');
    try {
      clock.mockImplementation(() => realNow() + LOAD_ACK_ROUTE_MS + 1000);
      await answer('set_weight', late.request);
      expect(appliedTo(gotA)).toEqual([]);
      // Within it, still answered.
      clock.mockImplementation(() => forwardedAt + LOAD_ACK_ROUTE_MS - 1000);
      await answer('set_weight', edge.request);
      expect(appliedTo(gotA)).toHaveLength(1);
    } finally {
      clock.mockRestore();
    }
  });

  it('sends no answer to a sender that has closed, nor to anyone else', async () => {
    const gotC: Array<Record<string, unknown>> = [];
    const c = await open(gotC);
    const fromC = await load(c, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-c-1' });
    await new Promise<void>((resolve) => {
      c.on('close', () => resolve());
      c.close();
    });
    await answer('set_weight', fromC.request);
    expect([...appliedTo(gotA), ...appliedTo(gotB), ...appliedTo(gotC)]).toEqual([]);
    // The server is still up and routing.
    const after = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-after' });
    await answer('set_weight', after.request);
    expect(appliedTo(gotA)).toHaveLength(1);
  });

  it('forgets the requests forwarded on a daemon link that dropped', async () => {
    const dropped = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-3' });
    const old = daemonSocket!;
    daemonSocket = null;
    old.close();
    await until('the daemon link back', () => daemonSocket !== null, 8000);
    await answer('set_weight', dropped.request);
    expect(appliedTo(gotA)).toEqual([]);
  });

  it("refuses a weight named for a lifter a committed switch replaced: nothing reaches the motor, none is routed", async () => {
    const liftersA = DEFAULT_USERS.USER_ONE_ID;
    const liftersB = DEFAULT_USERS.USER_TWO_ID;
    const activeIs = async (userId: string) =>
      until(`${userId} active`, () =>
        gotA.some((m) => m.type === 'session_state' && (m.state as { activeUserId?: string }).activeUserId === userId)
      );
    gotA.length = 0;
    gotB.length = 0;
    b.send(JSON.stringify({ type: 'set_active_user', userId: liftersA }));
    await activeIs(liftersA);
    await weightOff();
    const before = toDaemon.length;
    // The order found in review: B's switch is committed here, then A's owed weight arrives (sent before this client
    // heard of the switch). Refused to its sender, and nothing goes to the motor.
    b.send(JSON.stringify({ type: 'set_active_user', userId: liftersB }));
    await activeIs(liftersB);
    a.send(
      JSON.stringify({ type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-x', forUserId: liftersA })
    );
    await until('the refusal', () => gotA.some((m) => m.code === 'NOT_CURRENT'));
    expect(gotA.filter((m) => m.type === 'error')).toEqual([
      { type: 'error', code: 'NOT_CURRENT', command: 'set_weight', message: 'Refused: another lifter or workout is current' },
    ]);
    // To its sender only: the other client switched, and its own loads were never refused.
    expect(gotB.some((m) => m.type === 'error')).toBe(false);
    // The same order on one socket: the switch first, then the stale weight.
    gotA.length = 0;
    a.send(JSON.stringify({ type: 'set_active_user', userId: liftersA }));
    a.send(
      JSON.stringify({ type: 'set_weight', weight_lb: 70, require_disengaged: true, request: 'owed-a-y', forUserId: liftersB })
    );
    await until('the second refusal', () => gotA.some((m) => m.code === 'NOT_CURRENT'));
    // A weight for the lifter now active goes, without the lifter's name, and only its answer reaches its sender.
    const current = await load(a, {
      type: 'set_weight',
      weight_lb: 45,
      require_disengaged: true,
      request: 'owed-a-z',
      forUserId: liftersA,
    });
    expect(toDaemon.slice(before).filter((m) => m.type === 'set_weight')).toEqual([current]);
    expect(current.weight_lb).toBe(45);
    expect(current).not.toHaveProperty('forUserId');
    await answer('set_weight', current.request);
    expect(appliedTo(gotA)).toEqual([{ type: 'load_applied', command: 'set_weight', request: 'owed-a-z' }]);
  });

  it("refuses a weight named for a workout another one replaced, for the same lifter: nothing reaches the motor", async () => {
    const lifter = DEFAULT_USERS.USER_ONE_ID;
    gotA.length = 0;
    gotB.length = 0;
    a.send(JSON.stringify({ type: 'set_active_user', userId: lifter }));
    sessionCoordinator.setActiveSession('workout-1');
    await until('workout 1 current', () =>
      gotA.some((m) => m.type === 'session_state' && (m.state as { activeSessionId?: string }).activeSessionId === 'workout-1')
    );
    await weightOff();
    const before = toDaemon.length;
    try {
      // The same lifter starts another workout (here, or in another browser), then the first workout's owed weight
      // arrives: the lifter check passes, the workout's doesn't.
      sessionCoordinator.setActiveSession('workout-2');
      a.send(
        JSON.stringify({
          type: 'set_weight',
          weight_lb: 60,
          require_disengaged: true,
          request: 'owed-w1',
          forUserId: lifter,
          forSessionId: 'workout-1',
        })
      );
      await until('the refusal', () => gotA.some((m) => m.code === 'NOT_CURRENT'));
      expect(gotA.filter((m) => m.type === 'error')).toEqual([
        { type: 'error', code: 'NOT_CURRENT', command: 'set_weight', message: 'Refused: another lifter or workout is current' },
      ]);
      // Free Lift's weight (no workout) once a workout is current: refused too.
      gotA.length = 0;
      a.send(
        JSON.stringify({ type: 'set_weight', weight_lb: 50, require_disengaged: true, forUserId: lifter, forSessionId: null })
      );
      await until('the Free Lift refusal', () => gotA.some((m) => m.code === 'NOT_CURRENT'));
      // The current workout's weight goes, with neither name.
      const current = await load(a, {
        type: 'set_weight',
        weight_lb: 45,
        require_disengaged: true,
        request: 'owed-w2',
        forUserId: lifter,
        forSessionId: 'workout-2',
      });
      expect(toDaemon.slice(before).filter((m) => m.type === 'set_weight')).toEqual([current]);
      expect(current).not.toHaveProperty('forSessionId');
      expect(current).not.toHaveProperty('forUserId');
      await answer('set_weight', current.request);
      expect(appliedTo(gotA)).toEqual([{ type: 'load_applied', command: 'set_weight', request: 'owed-w2' }]);
      expect(gotB.some((m) => m.type === 'error')).toBe(false);
    } finally {
      sessionCoordinator.setActiveSession(null);
    }
    // No workout current (Free Lift): a weight named for none goes.
    const freeLift = await load(a, {
      type: 'set_weight',
      weight_lb: 55,
      require_disengaged: true,
      forUserId: lifter,
      forSessionId: null,
    });
    expect(freeLift.weight_lb).toBe(55);
    expect(freeLift).not.toHaveProperty('forSessionId');
  });
});
