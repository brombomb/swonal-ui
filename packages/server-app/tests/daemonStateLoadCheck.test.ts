import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { DAEMON_STATE_FRESH_MS } from '../src/server/daemonDecision';

// server-app checks a set_weight, or a flagged set_accessory, against the command daemon's own frames before it
// forwards it, never against a paired kiosk's (which replace the daemon's in what browsers are shown): a kiosk
// reading the weight on can't refuse what the daemon would take, and one reading it off can't pass what the daemon
// reads on. Unknown or stale never reads as off.

async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  while (!condition()) {
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 20));
  }
}

const pause = (ms: number) => new Promise((r) => setTimeout(r, ms));

/** A client of [srv] on [path], with what it receives. */
async function openClient(srv: SwonalServerHandle, path = '/ws') {
  const ws = new WebSocket(`ws://127.0.0.1:${srv.port}${path}`);
  const got: Array<Record<string, unknown>> = [];
  ws.on('message', (data) => got.push(JSON.parse(data.toString()) as Record<string, unknown>));
  await new Promise<void>((resolve) => ws.on('open', () => resolve()));
  return { ws, got };
}

describe("server-app's load checks read the command daemon's state", () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  const toDaemon: Array<Record<string, unknown>> = [];
  let srv: SwonalServerHandle;
  let browser: Awaited<ReturnType<typeof openClient>>;
  let kiosk: Awaited<ReturnType<typeof openClient>>;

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
    browser = await openClient(srv);
    await until('the daemon status', () => browser.got.some((m) => m.type === 'daemon_status' && m.connected));
    kiosk = await openClient(srv, '/ws/sync');
  });

  afterAll(async () => {
    kiosk?.ws.close();
    browser?.ws.close();
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  const daemonFrame = (fields: Record<string, unknown>) =>
    daemonSocket!.send(
      JSON.stringify({
        type: 'telemetry',
        mode: 'CUSTOM',
        link_lost: false,
        accessory: 'HANDLES',
        target_weight_lb: 40,
        ...fields,
      })
    );
  /**
   * Sends the daemon a frame with [fields] until the browser gets a reading of it: the daemon's relayed frame, or the
   * daemon_decision sent in its place while a paired kiosk's frames are shown. The server reads the daemon's state
   * from that frame before it relays anything of it, so a load sent after this is checked against it.
   */
  async function daemonReading(fields: { weight_enabled: boolean; link_lost?: boolean }) {
    const before = browser.got.length;
    const linkLost = fields.link_lost ?? false;
    const read = () =>
      browser.got
        .slice(before)
        .some(
          (m) =>
            ((m.type === 'telemetry' && m.source === 'daemon') || m.type === 'daemon_decision') &&
            m.weight_enabled === fields.weight_enabled &&
            m.link_lost === linkLost
        );
    // A daemon_decision that reads as the last one goes out at most every 250 ms, so keep the frames coming.
    for (let tries = 0; tries < 100 && !read(); tries += 1) {
      daemonFrame(fields);
      await pause(30);
    }
    await until('the daemon reading relayed', read);
  }
  const kioskFrame = (weightEnabled: boolean) =>
    kiosk.ws.send(JSON.stringify({ type: 'telemetry', weight_enabled: weightEnabled, accessory: 'HANDLES' }));

  /** Sends a flagged [type] from the browser: what came back to it, and whether the daemon got it. */
  async function load(type: 'set_weight' | 'set_accessory') {
    const before = browser.got.length;
    const sentBefore = toDaemon.filter((m) => m.type === type).length;
    browser.ws.send(
      JSON.stringify(
        type === 'set_weight'
          ? { type, weight_lb: 50, require_disengaged: true }
          : { type, accessory: 'BAR', require_disengaged: true }
      )
    );
    // The refusal is answered at once; a forward reaches the daemon at once.
    await until(`${type} answered or forwarded`, () =>
      browser.got.slice(before).some((m) => m.type === 'error' && m.command === type) ||
      toDaemon.filter((m) => m.type === type).length > sentBefore
    );
    await pause(100);
    return {
      refusal: browser.got.slice(before).find((m) => m.type === 'error' && m.command === type),
      forwarded: toDaemon.filter((m) => m.type === type).length > sentBefore,
    };
  }

  it('refuses a load while nothing is known of the daemon yet on this link (unknown is not off)', async () => {
    for (const type of ['set_weight', 'set_accessory'] as const) {
      const { refusal, forwarded } = await load(type);
      expect(forwarded).toBe(false);
      expect(refusal).toMatchObject({ code: 'ENGAGED', command: type });
      expect(String(refusal!.message)).toContain("hasn't reported the weight off");
    }
  });

  it("forwards a load the daemon reads off for, fresh, while a paired kiosk reads the weight on", async () => {
    daemonFrame({ weight_enabled: false });
    kioskFrame(true);
    await until('the kiosk frame shown', () =>
      browser.got.some((m) => m.type === 'telemetry' && m.source === 'kiosk' && m.weight_enabled === true)
    );
    for (const type of ['set_weight', 'set_accessory'] as const) {
      await daemonReading({ weight_enabled: false });
      const { refusal, forwarded } = await load(type);
      expect(refusal).toBeUndefined();
      expect(forwarded).toBe(true);
    }
  });

  it('refuses a load while the daemon reads the weight on, whatever the kiosk reads', async () => {
    kioskFrame(false);
    await daemonReading({ weight_enabled: true });
    for (const type of ['set_weight', 'set_accessory'] as const) {
      kioskFrame(false);
      const { refusal, forwarded } = await load(type);
      expect(forwarded).toBe(false);
      expect(refusal).toMatchObject({ code: 'ENGAGED', command: type });
      expect(String(refusal!.message)).toContain('while resistance is engaged');
    }
  });

  it("refuses a load LINK_LOST while the daemon's board link is down", async () => {
    await daemonReading({ weight_enabled: false, link_lost: true });
    for (const type of ['set_weight', 'set_accessory'] as const) {
      const { refusal, forwarded } = await load(type);
      expect(forwarded).toBe(false);
      expect(refusal).toMatchObject({ code: 'LINK_LOST', command: type });
    }
  });

  it("refuses a load once the daemon's last frame, off, is stale", async () => {
    await daemonReading({ weight_enabled: false });
    expect((await load('set_weight')).forwarded).toBe(true);
    // The kiosk keeps streaming the weight off; the daemon goes quiet.
    const deadline = Date.now() + DAEMON_STATE_FRESH_MS + 300;
    while (Date.now() < deadline) {
      kioskFrame(false);
      await pause(250);
    }
    for (const type of ['set_weight', 'set_accessory'] as const) {
      const { refusal, forwarded } = await load(type);
      expect(forwarded).toBe(false);
      expect(refusal).toMatchObject({ code: 'ENGAGED', command: type });
      expect(String(refusal!.message)).toContain("hasn't reported the weight off");
    }
  }, 10_000);
});
