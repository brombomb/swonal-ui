import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { homeAssistantBus } from '../src/server/integrations/homeAssistantBus';

// A /ws client's expect_accessory (the attachment its step owes, or null to clear it) goes on to the daemon, which
// holds Smart Handle / Bar engages while it differs from the active attachment. Only a known attachment or null goes
// out; anything else is refused to the sender and never reaches the daemon. Before this relay, server-app dropped it,
// so in the home-server setup a refused step's attachment was never declared.

async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  while (!condition()) {
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 20));
  }
}

/** A /ws client of [srv], with what it receives. */
async function openClient(srv: SwonalServerHandle) {
  const ws = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
  const got: Array<Record<string, unknown>> = [];
  ws.on('message', (data) => got.push(JSON.parse(data.toString()) as Record<string, unknown>));
  await new Promise<void>((resolve) => ws.on('open', () => resolve()));
  return { ws, got };
}

/** The server handles each client's messages in order: once its pong is back, everything before it is done. */
async function settled(c: { ws: WebSocket; got: Array<Record<string, unknown>> }) {
  const pongs = c.got.filter((m) => m.type === 'pong').length;
  c.ws.send(JSON.stringify({ type: 'ping' }));
  await until('the pong', () => c.got.filter((m) => m.type === 'pong').length > pongs);
}

describe('expect_accessory with a daemon link', () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  const toDaemon: Array<Record<string, unknown>> = [];
  let srv: SwonalServerHandle;
  let client: Awaited<ReturnType<typeof openClient>>;

  /** Has the daemon send a frame and waits until the client has it. */
  async function frame(fields: Record<string, unknown>) {
    const before = client.got.length;
    daemonSocket!.send(JSON.stringify({ type: 'telemetry', target_weight_lb: 40, ...fields }));
    await until('the frame relayed', () =>
      client.got.slice(before).some((m) => m.type === 'telemetry' && m.snapshot !== true)
    );
  }

  const declarations = () => toDaemon.filter((m) => m.type === 'expect_accessory');

  /**
   * The server forwards a client's ping to the daemon after handling everything the client sent before it: once the
   * daemon has that ping, whatever the server was going to forward before it has arrived.
   */
  async function daemonCaughtUp() {
    const pings = toDaemon.filter((m) => m.type === 'ping').length;
    client.ws.send(JSON.stringify({ type: 'ping' }));
    await until('the ping at the daemon', () => toDaemon.filter((m) => m.type === 'ping').length > pings);
  }

  beforeAll(async () => {
    daemon = new WebSocketServer({ port: 0, host: '127.0.0.1' });
    await new Promise<void>((resolve) => daemon.on('listening', () => resolve()));
    daemon.on('connection', (socket) => {
      daemonSocket = socket;
      socket.on('message', (data) => toDaemon.push(JSON.parse(data.toString()) as Record<string, unknown>));
    });
    srv = await createSwonalServer({
      port: 0,
      daemonWsUrl: `ws://127.0.0.1:${(daemon.address() as AddressInfo).port}`,
      daemonHttpUrl: 'http://127.0.0.1:9',
    });
    await until('the daemon link', () => daemonSocket !== null);
    client = await openClient(srv);
  });

  afterAll(async () => {
    client?.ws.close();
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  beforeEach(async () => {
    await frame({ weight_enabled: false, link_lost: false, accessory: 'HANDLES' });
    await settled(client);
    toDaemon.length = 0;
    client.got.length = 0;
  });

  it('forwards a declared attachment, normalized as the daemon normalizes it', async () => {
    client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: ' bar ' }));
    await until('the forward', () => declarations().length === 1);
    expect(declarations()).toEqual([{ type: 'expect_accessory', accessory: 'BAR' }]);
    await settled(client);
    expect(client.got.filter((m) => m.type === 'error')).toHaveLength(0);
  });

  it('forwards a clear (null) naming its owner, and refuses one naming none', async () => {
    client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: null, owner: '' }));
    client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR', owner: 'tab-z' }));
    client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: null, owner: 'tab-z' }));
    await until('the forwards', () => declarations().length === 2);
    // With the owner it names, which the daemon checks. One naming none is refused to its sender, not forwarded.
    expect(declarations()).toEqual([
      { type: 'expect_accessory', accessory: 'BAR', owner: 'tab-z' },
      { type: 'expect_accessory', accessory: null, owner: 'tab-z' },
    ]);
    expect(client.got.filter((m) => m.type === 'error')).toEqual([
      expect.objectContaining({ code: 'INVALID', command: 'expect_accessory' }),
    ]);
  });

  it('forwards it while the weight is on and while the board link is down: it changes nothing on the motor', async () => {
    await frame({ weight_enabled: true, link_lost: false, accessory: 'HANDLES' });
    client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR' }));
    await until('the forward under load', () => declarations().length === 1);
    await frame({ weight_enabled: false, link_lost: true, accessory: 'HANDLES' });
    client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR' }));
    await until('the forward with the link down', () => declarations().length === 2);
    await settled(client);
    expect(client.got.filter((m) => m.type === 'error')).toHaveLength(0);
  });

  it.each([
    ['an unknown attachment', { accessory: 'KETTLEBELL' }],
    ['an empty string', { accessory: '' }],
    ['a number', { accessory: 7 }],
    ['an object', { accessory: { name: 'BAR' } }],
    ['no accessory field', {}],
  ])('refuses %s to the sender only and never forwards it', async (_label, fields) => {
    const other = await openClient(srv);
    await settled(other);
    other.got.length = 0;
    try {
      client.ws.send(JSON.stringify({ type: 'expect_accessory', ...fields }));
      await daemonCaughtUp();
      await settled(client);
      await settled(other);
      expect(client.got.filter((m) => m.type === 'error')).toEqual([
        {
          type: 'error',
          code: 'INVALID',
          command: 'expect_accessory',
          message: 'Invalid accessory: expected one of HANDLES, BAR, ROPE, ANKLE_STRAPS, BODYWEIGHT or null',
        },
      ]);
      expect(other.got.some((m) => m.type === 'error')).toBe(false);
      expect(declarations()).toHaveLength(0);
    } finally {
      other.ws.close();
    }
  });

  it("relays the daemon's accessory_expectation reply and its held-engage safety_event to the clients", async () => {
    client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR' }));
    await until('the forward', () => declarations().length === 1);
    const reply = {
      type: 'accessory_expectation',
      expected_accessory: 'BAR',
      active_accessory: 'HANDLES',
      button_engage_held: true,
      weight_enabled: false,
      persisted: true,
      superseded: false,
    };
    daemonSocket!.send(JSON.stringify(reply));
    const held = {
      type: 'safety_event',
      reason: 'ACCESSORY_PENDING',
      source: 'button',
      expected_accessory: 'BAR',
      active_accessory: 'HANDLES',
      message: 'Refused',
      timestamp: 1,
    };
    daemonSocket!.send(JSON.stringify(held));
    await until('the relayed reply and event', () =>
      client.got.some((m) => m.type === 'accessory_expectation') && client.got.some((m) => m.type === 'safety_event')
    );
    expect(client.got.find((m) => m.type === 'accessory_expectation')).toEqual(reply);
    expect(client.got.find((m) => m.type === 'safety_event')).toEqual(held);
  });

  describe('Home Assistant', () => {
    afterEach(() => {
      vi.restoreAllMocks();
    });

    it('gets no safety cutout for a held button engage, and still gets a real cutout', async () => {
      const published = vi.spyOn(homeAssistantBus, 'publishSessionEvent').mockResolvedValue(undefined as never);
      const send = (reason: string) =>
        daemonSocket!.send(JSON.stringify({ type: 'safety_event', reason, source: 'button', timestamp: 1 }));
      const relayed = (reason: string) =>
        until(`${reason} relayed`, () => client.got.some((m) => m.type === 'safety_event' && m.reason === reason));
      // Sent in this order: once the cutout is relayed, the two held presses before it were handled too.
      send('ACCESSORY_PENDING');
      send('STEP_LOAD_PENDING');
      send('BAR_TILT_CUTOUT');
      await relayed('ACCESSORY_PENDING');
      await relayed('STEP_LOAD_PENDING');
      await relayed('BAR_TILT_CUTOUT');
      expect(published.mock.calls).toEqual([
        ['safety_cutout', expect.objectContaining({ reason: 'BAR_TILT_CUTOUT' })],
      ]);
    });

  });

  it('relays a clear only from the owner of the last web declaration, naming it to the daemon', async () => {
    const other = await openClient(srv);
    try {
      const errors = (got: Array<Record<string, unknown>>) => got.filter((m) => m.type === 'error');
      // A reloaded page's clear of tab-a's declaration, after tab-b declared: refused to its sender only.
      client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR', owner: 'tab-a' }));
      // Separate sockets: tab-b's goes out only once tab-a's reached the daemon, so it is the later one.
      await until("tab-a's declaration", () => declarations().length === 1);
      other.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'HANDLES', owner: 'tab-b' }));
      await until('both declarations', () => declarations().length === 2);
      client.ws.send(
        JSON.stringify({ type: 'expect_accessory', accessory: null, owner: 'tab-a', request: 'tab-a.1' })
      );
      await until('the refusal', () => errors(client.got).length === 1);
      // Naming the clear it answers.
      expect(errors(client.got)[0]).toMatchObject({
        code: 'NOT_OWNER',
        command: 'expect_accessory',
        request: 'tab-a.1',
      });
      // A refusal of a clear naming no request id, or not a valid one, names none.
      for (const request of [undefined, 7, 'x'.repeat(65)]) {
        const before = errors(client.got).length;
        client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: null, owner: 'tab-a', request }));
        await until('that refusal', () => errors(client.got).length === before + 1);
        expect(errors(client.got)[before]).toMatchObject({ code: 'NOT_OWNER' });
        expect(errors(client.got)[before]).not.toHaveProperty('request');
      }
      // One naming no owner is refused too (INVALID).
      client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: null }));
      await until('the INVALID refusal', () => errors(client.got).length === 5);
      expect(errors(client.got)[4]).toMatchObject({ code: 'INVALID', command: 'expect_accessory' });
      await daemonCaughtUp();
      expect(declarations()).toEqual([
        { type: 'expect_accessory', accessory: 'BAR', owner: 'tab-a' },
        { type: 'expect_accessory', accessory: 'HANDLES', owner: 'tab-b' },
      ]);
      // The owner's clear goes out, with its request id (the daemon echoes it if it refuses), and again (a resend,
      // as after NOT_PERSISTED). A declaration's request id isn't forwarded.
      other.ws.send(
        JSON.stringify({ type: 'expect_accessory', accessory: null, owner: 'tab-b', request: 'tab-b.1' })
      );
      other.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: null, owner: 'tab-b' }));
      other.ws.send(
        JSON.stringify({ type: 'expect_accessory', accessory: 'ROPE', owner: 'tab-b', request: 'tab-b.2' })
      );
      other.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: null, owner: 'tab-b', request: 7 }));
      await until('the clears', () => declarations().length === 6);
      expect(declarations().slice(2)).toEqual([
        { type: 'expect_accessory', accessory: null, owner: 'tab-b', request: 'tab-b.1' },
        { type: 'expect_accessory', accessory: null, owner: 'tab-b' },
        { type: 'expect_accessory', accessory: 'ROPE', owner: 'tab-b' },
        { type: 'expect_accessory', accessory: null, owner: 'tab-b' },
      ]);
      await settled(other);
      expect(errors(other.got)).toHaveLength(0);
    } finally {
      other.ws.close();
      // Leaves the last declaration naming no owner, as the other tests' messages do.
      client.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR' }));
      await until('the reset', () => declarations().at(-1)?.accessory === 'BAR');
    }
  });

  // Last in this block: it drops the daemon link, which the server takes a few seconds to bring back.
  it('names each daemon link in daemon_status, so a client that reconnects sees a link drop it missed', async () => {
    const statuses = (got: Array<Record<string, unknown>>) => got.filter((m) => m.type === 'daemon_status');
    /** The daemon_status a newly admitted client gets. */
    async function admitted(): Promise<Record<string, unknown>> {
      const c = await openClient(srv);
      try {
        await until("a new client's daemon_status", () => statuses(c.got).length > 0);
        return statuses(c.got)[0];
      } finally {
        c.ws.close();
      }
    }
    const first = await admitted();
    expect(first.connected).toBe(true);
    expect(typeof first.daemonLinkId).toBe('string');
    // A client admitted on the same link gets the same id.
    expect((await admitted()).daemonLinkId).toBe(first.daemonLinkId);
    // The link drops: null while down, also for a client admitted then.
    const old = daemonSocket!;
    daemonSocket = null;
    old.terminate();
    await until('the link down', () => statuses(client.got).some((m) => m.connected === false));
    expect(statuses(client.got).find((m) => m.connected === false)!.daemonLinkId).toBeNull();
    expect(await admitted()).toEqual({ type: 'daemon_status', connected: false, daemonLinkId: null });
    // It comes back with another id, which a client admitted (or reconnecting) now gets too.
    await until('the link back', () => statuses(client.got).some((m) => m.connected === true), 10000);
    const back = statuses(client.got).find((m) => m.connected === true)!.daemonLinkId;
    expect(typeof back).toBe('string');
    expect(back).not.toBe(first.daemonLinkId);
    expect((await admitted()).daemonLinkId).toBe(back);
  }, 20000);
});

describe('expect_accessory with no daemon link', () => {
  let srv: SwonalServerHandle;
  let sender: Awaited<ReturnType<typeof openClient>>;
  let other: Awaited<ReturnType<typeof openClient>>;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false, daemonHttpUrl: 'http://127.0.0.1:9' });
    sender = await openClient(srv);
    other = await openClient(srv);
    await settled(sender);
    await settled(other);
    sender.got.length = 0;
    other.got.length = 0;
  });

  afterAll(async () => {
    sender.ws.close();
    other.ws.close();
    await srv.close();
    await prisma.$disconnect();
  });

  it('is answered LINK_LOST to its sender only, so the client declares it again once the link is back', async () => {
    sender.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR' }));
    await settled(sender);
    await settled(other);
    expect(sender.got.filter((m) => m.type === 'error')).toEqual([
      {
        type: 'error',
        code: 'LINK_LOST',
        command: 'expect_accessory',
        message: 'Not declared: daemon not connected',
      },
    ]);
    expect(other.got.some((m) => m.type === 'error')).toBe(false);
  });

  it('takes no ownership from a declaration it could not forward (a later clear: LINK_LOST, not NOT_OWNER)', async () => {
    sender.got.length = 0;
    sender.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: 'BAR', owner: 'tab-a' }));
    sender.ws.send(JSON.stringify({ type: 'expect_accessory', accessory: null, owner: 'tab-b' }));
    await until('both answers', () => sender.got.filter((m) => m.type === 'error').length === 2);
    expect(sender.got.filter((m) => m.type === 'error').map((m) => m.code)).toEqual(['LINK_LOST', 'LINK_LOST']);
  });
});
