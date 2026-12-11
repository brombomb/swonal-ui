import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

// A remote set_weight while telemetry shows the weight engaged: the server's own pre-check refuses it with
// a coded error, flagged require_disengaged or not (a daemon older than the flag would apply a flagged one),
// and so does a flagged set_accessory (the web client flags every one). An unflagged set_accessory is the kiosk
// touchscreen's own pick, sent here while its local daemon link is down, and goes through.
describe('remote set_weight while the weight is engaged', () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  /** Set to turn the daemon away: a new link from server-app is closed at once. */
  let daemonDown = false;
  const toDaemon: Array<Record<string, unknown>> = [];
  let srv: SwonalServerHandle;
  let client: WebSocket;
  const received: Array<Record<string, unknown>> = [];

  async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  beforeAll(async () => {
    daemon = new WebSocketServer({ port: 0, host: '127.0.0.1' });
    await new Promise<void>((resolve) => daemon.on('listening', () => resolve()));
    daemon.on('connection', (socket) => {
      if (daemonDown) {
        socket.terminate();
        return;
      }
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
    client = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    client.on('message', (data) => received.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => client.on('open', () => resolve()));
    daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: true, target_weight_lb: 40 }));
    await until('the engaged frame relayed', () =>
      received.some((m) => m.type === 'telemetry' && m.weight_enabled === true && m.snapshot !== true)
    );
  });

  afterAll(async () => {
    client?.close();
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  beforeEach(() => {
    toDaemon.length = 0;
    received.length = 0;
  });

  it('refuses an unflagged one itself, with code ENGAGED naming the command', async () => {
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 60 }));
    await until('the refusal', () => received.some((m) => m.type === 'error'));
    const err = received.find((m) => m.type === 'error')!;
    expect(err.code).toBe('ENGAGED');
    expect(err.command).toBe('set_weight');
    expect(String(err.message)).toContain('resistance is engaged');
    await new Promise((r) => setTimeout(r, 100));
    expect(toDaemon.filter((m) => m.type === 'set_weight')).toHaveLength(0);
  });

  it('refuses a flagged one itself too, unmarked, to the sender', async () => {
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 60, require_disengaged: true }));
    await until('the refusal', () => received.some((m) => m.type === 'error'));
    const err = received.find((m) => m.type === 'error')!;
    expect(err.code).toBe('ENGAGED');
    expect(err.command).toBe('set_weight');
    expect(err.origin).toBeUndefined();
    await new Promise((r) => setTimeout(r, 100));
    expect(toDaemon.filter((m) => m.type === 'set_weight')).toHaveLength(0);
  });

  it('refuses a flagged set_accessory itself, unmarked, to the sender', async () => {
    client.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true }));
    await until('the refusal', () => received.some((m) => m.type === 'error'));
    const err = received.find((m) => m.type === 'error')!;
    expect(err.code).toBe('ENGAGED');
    expect(err.command).toBe('set_accessory');
    expect(err.origin).toBeUndefined();
    await new Promise((r) => setTimeout(r, 100));
    expect(toDaemon.filter((m) => m.type === 'set_accessory')).toHaveLength(0);
  });

  it("forwards an unflagged set_accessory, the lifter's own pick", async () => {
    client.send(JSON.stringify({ type: 'set_accessory', accessory: 'BAR' }));
    await until('the forward', () => toDaemon.some((m) => m.type === 'set_accessory'));
    expect(received.filter((m) => m.type === 'error')).toHaveLength(0);
  });

  // Last: it takes the daemon link down for good.
  it('refuses an engage during a safety event naming the command, so it is never taken for a load failure', async () => {
    daemonSocket!.send(
      JSON.stringify({ type: 'telemetry', weight_enabled: false, target_weight_lb: 40, safety_event: 'TILT' })
    );
    await until('the safety frame relayed', () =>
      received.some((m) => m.type === 'telemetry' && m.safety_event === 'TILT' && m.snapshot !== true)
    );
    for (const type of ['enable_weight', 'toggle_weight']) {
      received.length = 0;
      client.send(JSON.stringify({ type }));
      await until(`the ${type} refusal`, () => received.some((m) => m.type === 'error'));
      expect(received.filter((m) => m.type === 'error')).toEqual([
        expect.objectContaining({ command: type, message: expect.stringContaining('active safety event: TILT') }),
      ]);
    }
    await new Promise((r) => setTimeout(r, 100));
    expect(toDaemon.filter((m) => m.type === 'enable_weight' || m.type === 'toggle_weight')).toHaveLength(0);
    // Back to the engaged frame the other tests read.
    daemonSocket!.send(JSON.stringify({ type: 'telemetry', weight_enabled: true, target_weight_lb: 40 }));
    await until('the engaged frame relayed', () =>
      received.some((m) => m.type === 'telemetry' && m.weight_enabled === true && m.snapshot !== true)
    );
  });

  it('answers a flagged one LINK_LOST, not ENGAGED, once the daemon link is gone', async () => {
    daemonDown = true;
    daemonSocket!.terminate();
    await until('the daemon down', () => received.some((m) => m.type === 'daemon_status' && m.connected === false));
    received.length = 0;
    // The last cached frame still reads the weight engaged.
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 60, require_disengaged: true }));
    await until('the refusal', () => received.some((m) => m.type === 'error'));
    expect(received.filter((m) => m.type === 'error')).toEqual([
      expect.objectContaining({ code: 'LINK_LOST', command: 'set_weight' }),
    ]);
    await new Promise((r) => setTimeout(r, 100));
    expect(received.some((m) => m.type === 'telemetry' && m.snapshot === true)).toBe(false);
  });
});
