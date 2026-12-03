import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

// A remote set_weight while telemetry shows the weight engaged: the server's own pre-check refuses an
// unflagged one with a coded error (so a client can tell it from the daemon's refusal of a flagged load),
// and leaves one flagged require_disengaged to the daemon.
describe('remote set_weight while the weight is engaged', () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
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

  it('forwards one flagged require_disengaged to the daemon, which decides', async () => {
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 60, require_disengaged: true }));
    await until('the forward', () => toDaemon.some((m) => m.type === 'set_weight'));
    expect(toDaemon.find((m) => m.type === 'set_weight')).toMatchObject({ weight_lb: 60, require_disengaged: true });
    await new Promise((r) => setTimeout(r, 100));
    expect(received.filter((m) => m.type === 'error')).toHaveLength(0);
  });
});
