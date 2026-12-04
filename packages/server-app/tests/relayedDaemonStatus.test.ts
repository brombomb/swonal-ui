import WebSocket from 'ws';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle, SYNC_RELAY_FRESH_MS } from '../src/server/index';

// With no daemon of its own, server-app's frames come from a paired kiosk over /ws/sync, which speaks for a real
// motor: while they come its daemon_status says so (relayed), so a browser never takes the cached 'off' replay it
// sends on connect, or the absence of live frames from a stalled relay, as the weight off. Only while frames come:
// a kiosk with no motor, one whose frames stopped, or one gone relays nothing, so the web holds nothing for it.
describe("server-app's daemon_status reports a paired kiosk's relay", () => {
  const FRESH_MS = 1500;
  let srv: SwonalServerHandle;
  let base = '';
  const sockets: WebSocket[] = [];

  async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  /** A browser client on /ws, collecting its daemon_status messages and live (non-snapshot) telemetry, in order. */
  async function browser(): Promise<Array<Record<string, unknown>>> {
    const got: Array<Record<string, unknown>> = [];
    const ws = new WebSocket(`${base}/ws`);
    sockets.push(ws);
    ws.on('message', (data) => {
      const msg = JSON.parse(data.toString()) as Record<string, unknown>;
      if (msg.type === 'daemon_status' || (msg.type === 'telemetry' && msg.snapshot !== true)) got.push(msg);
    });
    await until('the first daemon_status', () => got.length > 0);
    return got;
  }

  const statuses = (got: Array<Record<string, unknown>>) => got.filter((m) => m.type === 'daemon_status');
  const lastStatus = (got: Array<Record<string, unknown>>) => statuses(got)[statuses(got).length - 1];

  async function syncClient(): Promise<WebSocket> {
    const ws = new WebSocket(`${base}/ws/sync`);
    sockets.push(ws);
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    return ws;
  }

  const frame = (kiosk: WebSocket) =>
    kiosk.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, target_weight_lb: 50 }));

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false, syncRelayFreshMs: FRESH_MS });
    base = `ws://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    for (const ws of sockets) ws.close();
    await srv.close();
    await prisma.$disconnect();
  });

  it('keeps the production window bounded, the one the daemon frames give way to it for', () => {
    expect(SYNC_RELAY_FRESH_MS).toBe(10_000);
  });

  it('is not relayed for a kiosk with no motor, relayed from its first frame, and not once it leaves', async () => {
    const got = await browser();
    expect(got[0]).toEqual({ type: 'daemon_status', connected: false, relayed: false });
    const kiosk = await syncClient();
    // Connected and streaming nothing (no motor): nothing relayed, to this browser or a new one.
    await new Promise((r) => setTimeout(r, 100));
    expect(statuses(got).every((s) => s.relayed === false)).toBe(true);
    expect((await browser())[0]).toEqual({ type: 'daemon_status', connected: false, relayed: false });
    frame(kiosk);
    await until('the relayed frame', () => got.some((m) => m.type === 'telemetry'));
    const relayedAt = got.findIndex((m) => m.type === 'daemon_status' && m.relayed === true);
    expect(relayedAt, 'told relayed before the first relayed frame').toBeGreaterThanOrEqual(0);
    expect(relayedAt).toBeLessThan(got.findIndex((m) => m.type === 'telemetry'));
    expect((await browser())[0]).toEqual({ type: 'daemon_status', connected: false, relayed: true });
    // The kiosk leaves within the window: every browser is told at once, and one connecting now isn't relayed.
    const before = statuses(got).length;
    kiosk.close();
    await until('the relay gone', () => statuses(got).length > before, FRESH_MS / 3);
    expect(lastStatus(got)).toEqual({ type: 'daemon_status', connected: false, relayed: false });
    expect((await browser())[0]).toEqual({ type: 'daemon_status', connected: false, relayed: false });
    // A kiosk (re)connecting within the window relays nothing until it streams: the gone kiosk's frames don't count.
    const again = await syncClient();
    await new Promise((r) => setTimeout(r, 100));
    expect(lastStatus(got).relayed).toBe(false);
    expect((await browser())[0]).toEqual({ type: 'daemon_status', connected: false, relayed: false });
    again.close();
  });

  it('lapses once frames stop for the window with the kiosk still connected, telling every browser', async () => {
    const kiosk = await syncClient();
    frame(kiosk);
    const got = await browser();
    await until('relayed', () => statuses(got).some((s) => s.relayed === true));
    const before = statuses(got).length;
    await until('the lapse', () => statuses(got).length > before, FRESH_MS * 10);
    expect(lastStatus(got)).toEqual({ type: 'daemon_status', connected: false, relayed: false });
    expect((await browser())[0]).toEqual({ type: 'daemon_status', connected: false, relayed: false });
    // Frames again: relayed again.
    frame(kiosk);
    await until('relayed again', () => lastStatus(got).relayed === true);
    kiosk.close();
    await until('the relay gone', () => lastStatus(got).relayed === false);
  });
});
