import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket from 'ws';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

// With no daemon link, server-app can't send a client's load. A load the client flagged itself (a kiosk's step
// weight or attachment) is answered with LINK_LOST, so the kiosk owes it until the link is back, and no snapshot
// shows it as applied. An unflagged one (the web UI, the no-daemon dev mode) still gets the cached snapshot.
describe('a client load server-app has no daemon link to send', () => {
  let srv: SwonalServerHandle;

  /** A /ws client of the server, with what it receives. */
  async function openClient() {
    const ws = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    const got: Array<Record<string, unknown>> = [];
    ws.on('message', (data) => got.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    return { ws, got };
  }

  async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  /** The server handles each client's messages in order: once its pong is back, everything before it is done. */
  async function settled(c: { ws: WebSocket; got: Array<Record<string, unknown>> }) {
    const pongs = c.got.filter((m) => m.type === 'pong').length;
    c.ws.send(JSON.stringify({ type: 'ping' }));
    await until('the pong', () => c.got.filter((m) => m.type === 'pong').length > pongs);
  }

  let sender: Awaited<ReturnType<typeof openClient>>;
  let other: Awaited<ReturnType<typeof openClient>>;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false, daemonHttpUrl: 'http://127.0.0.1:9' });
    sender = await openClient();
    other = await openClient();
  });

  afterAll(async () => {
    sender.ws.close();
    other.ws.close();
    await srv.close();
    await prisma.$disconnect();
  });

  beforeEach(async () => {
    await settled(sender);
    await settled(other);
    sender.got.length = 0;
    other.got.length = 0;
  });

  it('answers a flagged set_weight with LINK_LOST to its sender only, and shows no snapshot of it', async () => {
    sender.ws.send(JSON.stringify({ type: 'set_weight', weight_lb: 60, require_disengaged: true }));
    await settled(sender);
    await settled(other);
    expect(sender.got.filter((m) => m.type === 'error')).toEqual([
      expect.objectContaining({ type: 'error', code: 'LINK_LOST', command: 'set_weight' }),
    ]);
    expect(other.got.some((m) => m.type === 'error')).toBe(false);
    expect(sender.got.some((m) => m.type === 'telemetry')).toBe(false);
    expect(other.got.some((m) => m.type === 'telemetry')).toBe(false);
  });

  it('answers a flagged set_accessory the same way', async () => {
    sender.ws.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
    await settled(sender);
    await settled(other);
    expect(sender.got.filter((m) => m.type === 'error')).toEqual([
      expect.objectContaining({ type: 'error', code: 'LINK_LOST', command: 'set_accessory' }),
    ]);
    expect(other.got.some((m) => m.type === 'telemetry' || m.type === 'error')).toBe(false);
  });

  it('still shows an unflagged set_weight in a snapshot, as before', async () => {
    sender.ws.send(JSON.stringify({ type: 'set_weight', weight_lb: 65 }));
    await settled(sender);
    await settled(other);
    expect(sender.got.some((m) => m.type === 'error')).toBe(false);
    for (const c of [sender, other]) {
      expect(c.got).toContainEqual(expect.objectContaining({ type: 'telemetry', snapshot: true, target_weight_lb: 65 }));
    }
  });
});
