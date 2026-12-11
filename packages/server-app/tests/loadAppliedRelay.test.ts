import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, LOAD_ACK_ROUTE_MS, SwonalServerHandle } from '../src/server/index';

// The daemon answers a flagged set_weight / set_accessory that went to the motor with load_applied, naming the
// request the load named. The server forwards the request and sends the answer to the client whose load named it,
// and to no one else: another browser would take it for its own delivery loading.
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

  /** Sends [message] from [client] and waits until the daemon got it. */
  async function load(client: WebSocket, message: Record<string, unknown>) {
    await weightOff();
    const before = toDaemon.length;
    client.send(JSON.stringify(message));
    await until(`${String(message.type)} forwarded`, () => toDaemon.length > before);
    return toDaemon[toDaemon.length - 1];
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

  it('forwards the request and sends the answer to its sender only, once', async () => {
    const weight = await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-1' });
    expect(weight).toMatchObject({ type: 'set_weight', request: 'owed-a-1', require_disengaged: true });
    await answer('set_weight', 'owed-a-1');
    expect(appliedTo(gotA)).toEqual([{ type: 'load_applied', command: 'set_weight', request: 'owed-a-1' }]);
    expect(appliedTo(gotB)).toEqual([]);
    // Answered once: a second answer naming it goes to no one.
    await answer('set_weight', 'owed-a-1');
    expect(appliedTo(gotA)).toEqual([]);

    const pick = await load(b, {
      type: 'set_accessory',
      accessory: 'BAR',
      require_disengaged: true,
      request: 'owed-b-1',
    });
    expect(pick).toMatchObject({ type: 'set_accessory', request: 'owed-b-1' });
    await answer('set_accessory', 'owed-b-1');
    expect(appliedTo(gotB)).toEqual([{ type: 'load_applied', command: 'set_accessory', request: 'owed-b-1' }]);
    expect(appliedTo(gotA)).toEqual([]);
  });

  it('sends an answer naming no request, or one no client named, to no one', async () => {
    await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true });
    await answer('set_weight', null);
    expect(appliedTo(gotA)).toEqual([]);
    expect(appliedTo(gotB)).toEqual([]);
    await answer('set_weight', 'not-forwarded');
    expect([...appliedTo(gotA), ...appliedTo(gotB)]).toEqual([]);
    // An unflagged load's request isn't routed: only a load the client flagged waits for an answer. The server sends
    // every set_weight to the daemon flagged, so the daemon answers this one; it still goes to no one.
    const unflagged = await load(a, { type: 'set_weight', weight_lb: 60, request: 'owed-a-u' });
    expect(unflagged).toMatchObject({ require_disengaged: true, request: 'owed-a-u' });
    await answer('set_weight', 'owed-a-u');
    expect([...appliedTo(gotA), ...appliedTo(gotB)]).toEqual([]);
    await load(a, { type: 'set_accessory', accessory: 'ROPE', request: 'owed-a-2' });
    await answer('set_accessory', 'owed-a-2');
    expect(appliedTo(gotA)).toEqual([]);
    // Nor one longer than a request may be.
    const long = 'x'.repeat(65);
    await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: long });
    await answer('set_weight', long);
    expect(appliedTo(gotA)).toEqual([]);
  });

  it(`sends no answer coming more than ${LOAD_ACK_ROUTE_MS / 1000} s after its load went out`, async () => {
    await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-late' });
    await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-edge' });
    const realNow = performance.now.bind(performance);
    const forwardedAt = realNow();
    const clock = vi.spyOn(performance, 'now');
    try {
      clock.mockImplementation(() => realNow() + LOAD_ACK_ROUTE_MS + 1000);
      await answer('set_weight', 'owed-a-late');
      expect(appliedTo(gotA)).toEqual([]);
      // Within it, still answered.
      clock.mockImplementation(() => forwardedAt + LOAD_ACK_ROUTE_MS - 1000);
      await answer('set_weight', 'owed-a-edge');
      expect(appliedTo(gotA)).toHaveLength(1);
    } finally {
      clock.mockRestore();
    }
  });

  it('sends no answer to a sender that has closed, nor to anyone else', async () => {
    const gotC: Array<Record<string, unknown>> = [];
    const c = await open(gotC);
    await load(c, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-c-1' });
    await new Promise<void>((resolve) => {
      c.on('close', () => resolve());
      c.close();
    });
    await answer('set_weight', 'owed-c-1');
    expect([...appliedTo(gotA), ...appliedTo(gotB), ...appliedTo(gotC)]).toEqual([]);
    // The server is still up and routing.
    await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-after' });
    await answer('set_weight', 'owed-a-after');
    expect(appliedTo(gotA)).toHaveLength(1);
  });

  it('forgets the requests forwarded on a daemon link that dropped', async () => {
    await load(a, { type: 'set_weight', weight_lb: 60, require_disengaged: true, request: 'owed-a-3' });
    const old = daemonSocket!;
    daemonSocket = null;
    old.close();
    await until('the daemon link back', () => daemonSocket !== null, 8000);
    await answer('set_weight', 'owed-a-3');
    expect(appliedTo(gotA)).toEqual([]);
  });
});
