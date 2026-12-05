import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

// A browser's set_accessory changes the attachment only while the weight is off: the web client flags every one
// require_disengaged, so a remote pick is refused under load instead of turning the weight off first. An unflagged
// one is the kiosk touchscreen's own pick or engage handoff, sent here while the kiosk's local daemon link is down:
// it goes through as it came, and the daemon turns the weight off first, as over the kiosk's local link.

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

describe('a browser set_accessory with a daemon link', () => {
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
    await frame({ weight_enabled: false, link_lost: false });
    await settled(client);
    toDaemon.length = 0;
    client.got.length = 0;
  });

  it('reaches the daemon flagged require_disengaged', async () => {
    client.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
    await until('the forward', () => toDaemon.some((m) => m.type === 'set_accessory'));
    expect(toDaemon.find((m) => m.type === 'set_accessory')).toMatchObject({
      accessory: 'BAR',
      require_disengaged: true,
    });
  });

  it("forwards a kiosk's unflagged pick unflagged, even while the last frame reads the weight on", async () => {
    // The kiosk's engage handoff: its held attachment, then enable_weight on the same socket. A refusal would let
    // that enable start the set on the old attachment.
    await frame({ weight_enabled: true });
    client.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR' }));
    await until('the forward', () => toDaemon.some((m) => m.type === 'set_accessory'));
    expect(toDaemon.find((m) => m.type === 'set_accessory')!.require_disengaged).toBeUndefined();
    await settled(client);
    expect(client.got.filter((m) => m.type === 'error')).toHaveLength(0);
  });

  it('is refused ENGAGED to the sender, and not sent, while the last frame reads the weight on', async () => {
    await frame({ weight_enabled: true });
    client.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
    await settled(client);
    expect(client.got.filter((m) => m.type === 'error')).toEqual([
      expect.objectContaining({ code: 'ENGAGED', command: 'set_accessory' }),
    ]);
    expect(client.got.find((m) => m.type === 'error')!.origin).toBeUndefined();
    expect(toDaemon.filter((m) => m.type === 'set_accessory' || m.type === 'disable_weight')).toHaveLength(0);
  });

  it("relays the daemon's refusal as its own only to the browser that picked, and marked to the others", async () => {
    const other = await openClient(srv);
    await settled(other);
    try {
      client.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'ROPE', require_disengaged: true }));
      await until('the forward', () => toDaemon.some((m) => m.type === 'set_accessory'));
      // A button engage just happened: the daemon refuses it (its refusal names no request).
      daemonSocket!.send(JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_accessory', message: 'Refused' }));
      const errors = (c: { got: Array<Record<string, unknown>> }) => c.got.filter((m) => m.type === 'error');
      await until('the relayed refusal', () => errors(client).length === 1 && errors(other).length === 1);
      expect(errors(client)[0].origin).toBeUndefined();
      expect(errors(other)[0]).toMatchObject({ code: 'ENGAGED', command: 'set_accessory', origin: 'other-client' });
    } finally {
      other.ws.close();
    }
  });

  it("still relays the refusal to the browser that picked after a kiosk's unflagged pick goes out", async () => {
    const kiosk = await openClient(srv);
    await settled(kiosk);
    try {
      client.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'ROPE', require_disengaged: true }));
      await until('the forward', () => toDaemon.filter((m) => m.type === 'set_accessory').length === 1);
      // The kiosk's touchscreen pick, unflagged: the daemon never refuses it with a code.
      kiosk.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'HANDLES' }));
      await until('the kiosk forward', () => toDaemon.filter((m) => m.type === 'set_accessory').length === 2);
      daemonSocket!.send(JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_accessory', message: 'Refused' }));
      const errors = (c: { got: Array<Record<string, unknown>> }) => c.got.filter((m) => m.type === 'error');
      await until('the relayed refusal', () => errors(client).length === 1 && errors(kiosk).length === 1);
      expect(errors(client)[0].origin).toBeUndefined();
      expect(errors(kiosk)[0].origin).toBe('other-client');
    } finally {
      kiosk.ws.close();
    }
  });

  it('relays a second refusal in one round trip as it came to the earlier sender too', async () => {
    const later = await openClient(srv);
    const idle = await openClient(srv);
    await settled(later);
    await settled(idle);
    try {
      // The earlier one (a kiosk's step attachment), then another client's pick, both forwarded.
      client.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
      await until('the first forward', () => toDaemon.filter((m) => m.type === 'set_accessory').length === 1);
      later.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'ROPE', require_disengaged: true }));
      await until('the second forward', () => toDaemon.filter((m) => m.type === 'set_accessory').length === 2);
      // The weight came on before the daemon ran either: it refuses both.
      for (let i = 0; i < 2; i++) {
        daemonSocket!.send(JSON.stringify({ type: 'error', code: 'ENGAGED', command: 'set_accessory', message: 'Refused' }));
      }
      const errors = (c: { got: Array<Record<string, unknown>> }) => c.got.filter((m) => m.type === 'error');
      await until('both refusals relayed', () => [client, later, idle].every((c) => errors(c).length === 2));
      expect(errors(client).some((m) => m.origin === undefined)).toBe(true);
      expect(errors(later)[0].origin).toBeUndefined();
      expect(errors(idle).every((m) => m.origin === 'other-client')).toBe(true);
    } finally {
      later.ws.close();
      idle.ws.close();
    }
  });

  it("is refused LINK_LOST, and not sent, while the daemon's frames report its board link down", async () => {
    await frame({ weight_enabled: false, link_lost: true });
    client.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
    await settled(client);
    expect(client.got.filter((m) => m.type === 'error')).toEqual([
      expect.objectContaining({ code: 'LINK_LOST', command: 'set_accessory' }),
    ]);
    expect(toDaemon.filter((m) => m.type === 'set_accessory')).toHaveLength(0);
  });
});

describe('a browser set_accessory with no daemon link', () => {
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

  it('is answered LINK_LOST to its sender only, and no snapshot shows it as applied', async () => {
    sender.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
    await settled(sender);
    await settled(other);
    expect(sender.got.filter((m) => m.type === 'error')).toEqual([
      expect.objectContaining({ type: 'error', code: 'LINK_LOST', command: 'set_accessory' }),
    ]);
    expect(other.got.some((m) => m.type === 'error')).toBe(false);
    for (const c of [sender, other]) {
      expect(c.got.some((m) => m.type === 'telemetry')).toBe(false);
    }
  });
});
