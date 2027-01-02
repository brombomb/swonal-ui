import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { sessionCoordinator } from '../src/server/services/sessionState';

async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  while (!condition()) {
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 20));
  }
}

async function openClient(srv: SwonalServerHandle, path = '/ws') {
  const ws = new WebSocket(`ws://127.0.0.1:${srv.port}${path}`);
  const got: Array<Record<string, unknown>> = [];
  ws.on('message', (data) => got.push(JSON.parse(data.toString()) as Record<string, unknown>));
  await new Promise<void>((resolve) => ws.on('open', () => resolve()));
  return { ws, got };
}

describe('Rest timer auto-cancellation on weight engage and set start', () => {
  describe('SessionCoordinator', () => {
    beforeEach(() => {
      sessionCoordinator.setActiveSession(null, null);
      sessionCoordinator.setRestTimer(null);
    });

    it('clearRestTimerIfActive clears an active timer and is a no-op when idle', () => {
      let changes = 0;
      const onChange = () => { changes += 1; };
      sessionCoordinator.on('state_changed', onChange);
      try {
        expect(sessionCoordinator.clearRestTimerIfActive()).toBe(false);
        expect(changes).toBe(0);

        sessionCoordinator.setRestTimer(Date.now() + 60_000);
        expect(sessionCoordinator.getState().restTimerEndsAt).not.toBeNull();
        changes = 0;

        expect(sessionCoordinator.clearRestTimerIfActive()).toBe(true);
        expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
        expect(changes).toBe(1);

        // Second call while idle does nothing.
        expect(sessionCoordinator.clearRestTimerIfActive()).toBe(false);
        expect(changes).toBe(1);
      } finally {
        sessionCoordinator.off('state_changed', onChange);
      }
    });

    it('setActiveSession clears an active rest timer when starting a new session', () => {
      sessionCoordinator.setActiveSession('sess-1');
      const endsAt = Date.now() + 60_000;
      sessionCoordinator.setRestTimer(endsAt);

      // Re-asserting the same session preserves the rest timer.
      sessionCoordinator.setActiveSession('sess-1', 'ex-1');
      expect(sessionCoordinator.getState().restTimerEndsAt).toBe(endsAt);

      // Starting a new session clears the leftover rest timer.
      sessionCoordinator.setActiveSession('sess-2');
      expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
    });
  });

  describe('WebSocket telemetry and offline engage broadcast', () => {
    let daemon: WebSocketServer;
    let daemonSocket: WebSocket | null = null;
    let srv: SwonalServerHandle;
    let browser: Awaited<ReturnType<typeof openClient>>;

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
      await until('daemon link', () => daemonSocket !== null);
      browser = await openClient(srv);
      await until('initial session_state', () => browser.got.some((m) => m.type === 'session_state'));
    });

    afterAll(async () => {
      browser?.ws.close();
      await srv.close();
      await new Promise<void>((resolve) => daemon.close(() => resolve()));
      await prisma.$disconnect();
    });

    beforeEach(() => {
      sessionCoordinator.clearRestTimerIfActive();
      browser.got.length = 0;
    });

    const daemonFrame = (fields: Record<string, unknown>) =>
      daemonSocket!.send(
        JSON.stringify({ type: 'telemetry', mode: 'CUSTOM', link_lost: false, target_weight_lb: 40, ...fields })
      );

    it('cancels active rest timer and broadcasts session_state when daemon telemetry engages weight', async () => {
      sessionCoordinator.setRestTimer(Date.now() + 90_000);
      await until('active rest broadcast', () =>
        browser.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt !== null)
      );
      browser.got.length = 0;

      daemonFrame({ weight_enabled: false });
      await until('disengaged frame', () => browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === false));
      expect(sessionCoordinator.getState().restTimerEndsAt).not.toBeNull();

      daemonFrame({ weight_enabled: true });
      await until('rest cleared broadcast', () =>
        browser.got.some(
          (m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === null
        )
      );
      expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
    });

    it('cancels active rest timer when held_press_confirming transitions into confirmed engagement', async () => {
      daemonFrame({ weight_enabled: false });
      await until('disengaged frame', () => browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === false));
      browser.got.length = 0;

      sessionCoordinator.setRestTimer(Date.now() + 90_000);
      await until('active rest broadcast', () =>
        browser.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt !== null)
      );
      browser.got.length = 0;

      // Refused handle press latch must not cancel rest timer.
      daemonFrame({ weight_enabled: true, held_press_confirming: true });
      await until('held press frame', () => browser.got.some((m) => m.type === 'telemetry' && m.held_press_confirming === true));
      expect(sessionCoordinator.getState().restTimerEndsAt).not.toBeNull();

      // Transitioning from held_press_confirming into confirmed engagement cancels rest timer.
      daemonFrame({ weight_enabled: true, held_press_confirming: false });
      await until('rest cleared after held press confirms', () =>
        browser.got.some(
          (m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === null
        )
      );
      expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
    });

    it('preserves rest timer started while weight is already engaged across subsequent engaged frames', async () => {
      daemonFrame({ weight_enabled: false });
      await until('disengaged frame', () => browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === false));
      daemonFrame({ weight_enabled: true, held_press_confirming: false });
      await until('initial engaged frame', () => browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === true));
      browser.got.length = 0;

      // Start a rest timer while weight is already engaged (e.g. logging a set before release).
      const endsAt = Date.now() + 90_000;
      sessionCoordinator.setRestTimer(endsAt);
      await until('active rest broadcast', () =>
        browser.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === endsAt)
      );
      browser.got.length = 0;

      // Subsequent engaged frames must not cancel the preserved rest timer.
      daemonFrame({ weight_enabled: true, rep_count: 1, held_press_confirming: false });
      daemonFrame({ weight_enabled: true, rep_count: 2, held_press_confirming: false });
      await until('second engaged frame', () => browser.got.some((m) => m.type === 'telemetry' && m.rep_count === 2));
      expect(sessionCoordinator.getState().restTimerEndsAt).toBe(endsAt);
      expect(browser.got.filter((m) => m.type === 'session_state')).toHaveLength(0);
    });

    it('cancels active rest timer on device_enabled=true and ignores held_press_confirming=true', async () => {
      daemonFrame({ weight_enabled: false });
      await until('disengaged frame', () => browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === false));
      browser.got.length = 0;

      sessionCoordinator.setRestTimer(Date.now() + 90_000);
      await until('active rest broadcast', () =>
        browser.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt !== null)
      );
      browser.got.length = 0;

      // Refused handle press latch must not cancel rest timer.
      daemonFrame({ weight_enabled: true, held_press_confirming: true });
      await until('held press frame', () => browser.got.some((m) => m.type === 'telemetry' && m.held_press_confirming === true));
      expect(sessionCoordinator.getState().restTimerEndsAt).not.toBeNull();

      // Genuine device_enabled telemetry cancels rest timer.
      daemonFrame({ device_enabled: true });
      await until('rest cleared on device_enabled', () =>
        browser.got.some(
          (m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === null
        )
      );
      expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
    });

    it('does not emit spurious session_state when weight engages with no active rest timer', async () => {
      expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
      browser.got.length = 0;

      daemonFrame({ weight_enabled: false });
      daemonFrame({ weight_enabled: true });
      await until('engaged frame', () => browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === true));

      expect(browser.got.filter((m) => m.type === 'session_state')).toHaveLength(0);
    });

    it('cancels active rest timer when paired kiosk sync telemetry reports weight_enabled=true', async () => {
      const kioskSync = await openClient(srv, '/ws/sync');
      try {
        kioskSync.ws.send(JSON.stringify({ type: 'telemetry', weight_enabled: false, target_weight_lb: 50 }));
        await until('kiosk sync disengaged frame', () =>
          browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === false && m.target_weight_lb === 50)
        );
        browser.got.length = 0;

        sessionCoordinator.setRestTimer(Date.now() + 60_000);
        await until('active rest broadcast', () =>
          browser.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt !== null)
        );
        browser.got.length = 0;

        kioskSync.ws.send(JSON.stringify({ type: 'telemetry', weight_enabled: true, target_weight_lb: 50 }));
        await until('rest cleared by kiosk sync telemetry', () =>
          browser.got.some(
            (m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === null
          )
        );
        expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
      } finally {
        kioskSync.ws.close();
        await until('kiosk sync closed', () =>
          browser.got.some((m) => m.type === 'tonal_sync_status' && m.connected === false)
        );
      }
    });

    it('preserves rest timer across daemon-to-kiosk handoff and kiosk reconnect while already engaged', async () => {
      // Ensure daemon is the active source and reports engaged weight.
      daemonFrame({ weight_enabled: false, target_weight_lb: 45 });
      await until('daemon disengaged', () =>
        browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === false && m.target_weight_lb === 45)
      );
      daemonFrame({ weight_enabled: true, target_weight_lb: 45 });
      await until('daemon engaged', () =>
        browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === true && m.target_weight_lb === 45)
      );
      browser.got.length = 0;

      // Start a rest timer while weight is already engaged.
      const endsAt = Date.now() + 60_000;
      sessionCoordinator.setRestTimer(endsAt);
      await until('active rest broadcast', () =>
        browser.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === endsAt)
      );
      browser.got.length = 0;

      // Handoff to kiosk_sync while weight stays engaged must not cancel the rest timer.
      const kioskSync1 = await openClient(srv, '/ws/sync');
      try {
        kioskSync1.ws.send(JSON.stringify({ type: 'telemetry', weight_enabled: true, target_weight_lb: 55 }));
        await until('kiosk sync handoff engaged frame', () =>
          browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === true && m.target_weight_lb === 55)
        );
        expect(sessionCoordinator.getState().restTimerEndsAt).toBe(endsAt);
        expect(browser.got.filter((m) => m.type === 'session_state')).toHaveLength(0);
      } finally {
        kioskSync1.ws.close();
      }
      await until('kiosk sync disconnected', () =>
        browser.got.some((m) => m.type === 'tonal_sync_status' && m.connected === false)
      );
      browser.got.length = 0;

      // Reconnecting kiosk_sync while weight is still engaged establishes unknown->true history without cancelling.
      const kioskSync2 = await openClient(srv, '/ws/sync');
      try {
        kioskSync2.ws.send(JSON.stringify({ type: 'telemetry', weight_enabled: true, target_weight_lb: 60 }));
        await until('kiosk sync reconnect engaged frame', () =>
          browser.got.some((m) => m.type === 'telemetry' && m.weight_enabled === true && m.target_weight_lb === 60)
        );
        expect(sessionCoordinator.getState().restTimerEndsAt).toBe(endsAt);
        expect(browser.got.filter((m) => m.type === 'session_state')).toHaveLength(0);
      } finally {
        kioskSync2.ws.close();
        await until('kiosk sync 2 closed', () =>
          browser.got.some((m) => m.type === 'tonal_sync_status' && m.connected === false)
        );
      }
    });

    it('cancels active rest timer on offline/mock enable_weight command', async () => {
      const offlineSrv = await createSwonalServer({ port: 0, connectDaemonWs: false });
      const client = await openClient(offlineSrv);
      try {
        await until('offline initial session_state', () => client.got.some((m) => m.type === 'session_state'));
        sessionCoordinator.setRestTimer(Date.now() + 60_000);
        await until('offline rest active', () =>
          client.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt !== null)
        );
        client.got.length = 0;

        client.ws.send(JSON.stringify({ type: 'enable_weight' }));
        await until('offline rest cleared', () =>
          client.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === null)
        );
        expect(sessionCoordinator.getState().restTimerEndsAt).toBeNull();
      } finally {
        client.ws.close();
        await offlineSrv.close();
      }
    });

    it('preserves rest timer on redundant offline enable_weight when already engaged', async () => {
      const offlineSrv = await createSwonalServer({ port: 0, connectDaemonWs: false });
      const client = await openClient(offlineSrv);
      try {
        await until('offline initial session_state', () => client.got.some((m) => m.type === 'session_state'));
        client.got.length = 0;

        // First engage weight offline.
        client.ws.send(JSON.stringify({ type: 'enable_weight' }));
        await until('offline weight engaged', () =>
          client.got.some((m) => m.type === 'telemetry' && m.weight_enabled === true)
        );

        // Start a rest timer while weight is already engaged.
        const endsAt = Date.now() + 60_000;
        sessionCoordinator.setRestTimer(endsAt);
        await until('offline rest active', () =>
          client.got.some((m) => m.type === 'session_state' && (m.state as { restTimerEndsAt: number | null }).restTimerEndsAt === endsAt)
        );
        client.got.length = 0;

        // Redundant enable_weight while already engaged must preserve the rest timer.
        client.ws.send(JSON.stringify({ type: 'enable_weight' }));
        await until('redundant enable telemetry broadcast', () =>
          client.got.some((m) => m.type === 'telemetry' && m.weight_enabled === true)
        );
        expect(sessionCoordinator.getState().restTimerEndsAt).toBe(endsAt);
        expect(client.got.filter((m) => m.type === 'session_state')).toHaveLength(0);
      } finally {
        client.ws.close();
        await offlineSrv.close();
      }
    });
  });
});
