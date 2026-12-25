import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

// The browser owes a refused step load against the command daemon's own readings: each relayed frame says where it
// came from, and while a paired kiosk's frames are shown the daemon's readings go out as daemon_decision.

async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  while (!condition()) {
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 20));
  }
}

/** A client of [srv] on [path], with what it receives. */
async function openClient(srv: SwonalServerHandle, path = '/ws') {
  const ws = new WebSocket(`ws://127.0.0.1:${srv.port}${path}`);
  const got: Array<Record<string, unknown>> = [];
  ws.on('message', (data) => got.push(JSON.parse(data.toString()) as Record<string, unknown>));
  await new Promise<void>((resolve) => ws.on('open', () => resolve()));
  return { ws, got };
}

describe("server-app's frames and daemon readings for the browser", () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  let srv: SwonalServerHandle;
  let browser: Awaited<ReturnType<typeof openClient>>;
  let linkId: string;

  beforeAll(async () => {
    daemon = new WebSocketServer({ port: 0, host: '127.0.0.1' });
    await new Promise<void>((resolve) => daemon.on('listening', () => resolve()));
    daemon.on('connection', (socket) => {
      daemonSocket = socket;
    });
    srv = await createSwonalServer({
      port: 0,
      daemonWsUrl: `ws://127.0.0.1:${(daemon.address() as AddressInfo).port}`,
      daemonHttpUrl: 'http://127.0.0.1:9',
    });
    await until('the daemon link', () => daemonSocket !== null);
    browser = await openClient(srv);
    await until('the daemon link id', () =>
      browser.got.some((m) => m.type === 'daemon_status' && typeof m.daemonLinkId === 'string')
    );
    linkId = browser.got.filter((m) => m.type === 'daemon_status').pop()!.daemonLinkId as string;
    // The snapshot a browser gets on connecting is no reading of the daemon: it carries no source.
    const snapshot = browser.got.find((m) => m.type === 'telemetry' && m.snapshot === true);
    if (snapshot) {
      expect(snapshot).not.toHaveProperty('source');
      expect(snapshot).not.toHaveProperty('daemonLinkId');
    }
  });

  afterAll(async () => {
    browser?.ws.close();
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  const daemonFrame = (fields: Record<string, unknown>) =>
    daemonSocket!.send(
      JSON.stringify({ type: 'telemetry', mode: 'CUSTOM', link_lost: false, target_weight_lb: 40, ...fields })
    );

  it("tags the daemon's frame with its source and link, then a paired kiosk's as the kiosk's", async () => {
    let before = browser.got.length;
    daemonFrame({ weight_enabled: false, accessory: 'BAR' });
    await until('the daemon frame', () => browser.got.slice(before).some((m) => m.type === 'telemetry' && m.source === 'daemon'));
    expect(browser.got.slice(before).find((m) => m.type === 'telemetry' && m.source === 'daemon')).toMatchObject({
      source: 'daemon',
      daemonLinkId: linkId,
      accessory: 'BAR',
    });

    const kiosk = await openClient(srv, '/ws/sync');
    try {
      before = browser.got.length;
      // Even one that claims to be the daemon's.
      kiosk.ws.send(
        JSON.stringify({
          type: 'telemetry',
          weight_enabled: true,
          accessory: 'HANDLES',
          source: 'daemon',
          daemonLinkId: linkId,
        })
      );
      await until('the kiosk frame', () => browser.got.slice(before).some((m) => m.type === 'telemetry' && m.source === 'kiosk'));
      const shown = browser.got.slice(before).find((m) => m.type === 'telemetry' && m.source === 'kiosk')!;
      // Merged over the daemon's last frame, but the kiosk's: no daemon link id on it.
      expect(shown).toMatchObject({ source: 'kiosk', weight_enabled: true, accessory: 'HANDLES' });
      expect(shown).not.toHaveProperty('daemonLinkId');
      // Nor does the cache keep the kiosk's claim: a browser connecting now gets a snapshot without it.
      const late = await openClient(srv);
      try {
        await until('the late snapshot', () => late.got.some((m) => m.type === 'telemetry' && m.snapshot === true));
        const replay = late.got.find((m) => m.type === 'telemetry' && m.snapshot === true)!;
        expect(replay).toMatchObject({ accessory: 'HANDLES' });
        expect(replay).not.toHaveProperty('source');
        expect(replay).not.toHaveProperty('daemonLinkId');
      } finally {
        late.ws.close();
      }

      // The daemon's frames are not shown while the kiosk streams; its readings go out as daemon_decision.
      before = browser.got.length;
      daemonFrame({ weight_enabled: false, accessory: 'BAR', target_weight_lb: 60 });
      await until('the daemon reading', () => browser.got.slice(before).some((m) => m.type === 'daemon_decision'));
      expect(browser.got.slice(before).find((m) => m.type === 'daemon_decision')).toMatchObject({
        daemonLinkId: linkId,
        weight_enabled: false,
        link_lost: false,
        mode: 'CUSTOM',
        accessory: 'BAR',
        target_weight_lb: 60,
      });
      expect(browser.got.slice(before).some((m) => m.type === 'telemetry')).toBe(false);
    } finally {
      kiosk.ws.close();
    }
  });
});
