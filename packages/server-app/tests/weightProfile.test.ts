import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { refusalNotice } from '../src/client/src/utils/motorCommands';

describe('set_weight profile from the companion', () => {
  let srv: SwonalServerHandle;
  let wsUrl: string;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    wsUrl = `ws://127.0.0.1:${srv.port}/ws`;
  });

  afterAll(async () => {
    await srv.close();
  });

  // With no daemon connected the server echoes the forwarded set_weight back as telemetry,
  // so the telemetry's profile_mode is the profile the daemon would have been sent.
  async function sendSetWeight(weightLb: number, profile: string): Promise<Record<string, unknown>> {
    const ws = new WebSocket(wsUrl);
    // Ignore the telemetry sent on connect: wait for the frame that carries this weight, or an error.
    const reply = new Promise<Record<string, unknown>>((resolve) => {
      ws.on('message', (data) => {
        const msg = JSON.parse(data.toString()) as Record<string, unknown>;
        const forThisSend = msg.type === 'telemetry' && msg.target_weight_lb === weightLb;
        if (msg.type === 'error' || forThisSend) resolve(msg);
      });
    });
    await new Promise<void>((resolve) => ws.on('open', () => resolve()));
    ws.send(JSON.stringify({ type: 'set_weight', weight_lb: weightLb, profile, modifier_pct: 25 }));
    const msg = await reply;
    ws.close();
    return msg;
  }

  it('accepts smart_flex and forwards it in lower case', async () => {
    const msg = await sendSetWeight(21, 'smart_flex');
    expect(msg.type).toBe('telemetry');
    expect(msg.profile_mode).toBe('smart_flex');
  });

  it('forwards an upper-case profile in lower case', async () => {
    const msg = await sendSetWeight(22, 'ECCENTRIC');
    expect(msg.type).toBe('telemetry');
    expect(msg.profile_mode).toBe('eccentric');
  });

  it('accepts each combined mode in any case and forwards it in canonical lower case', async () => {
    const sends: Array<[number, string, string]> = [
      [31, 'eccentric+spotter', 'eccentric+spotter'],
      [32, 'ECCENTRIC+BURNOUT', 'eccentric+burnout'],
      [33, 'chains+spotter', 'chains+spotter'],
      [34, ' Chains+Burnout ', 'chains+burnout'],
      [35, 'smart_flex+spotter', 'smart_flex+spotter'],
      [36, 'Smart_Flex+Burnout', 'smart_flex+burnout'],
    ];
    for (const [weightLb, profile, forwarded] of sends) {
      const msg = await sendSetWeight(weightLb, profile);
      expect(msg.type, profile).toBe('telemetry');
      expect(msg.profile_mode, profile).toBe(forwarded);
    }
  });

  it('refuses anything but the six exact combined modes', async () => {
    const nearMisses = [
      'standard+spotter',
      'burnout+chains',
      'spotter+burnout',
      'chains+eccentric',
      'bell_eccentric+spotter',
      'chains+burnout+spotter',
      'chains + burnout',
      'chains+',
    ];
    for (const [i, profile] of nearMisses.entries()) {
      const msg = await sendSetWeight(41 + i, profile);
      expect(msg.type, profile).toBe('error');
      expect(msg.command, profile).toBe('set_weight');
      expect(String(msg.message), profile).toContain('Invalid weight profile');
    }
  });

  it('refuses an unknown profile', async () => {
    const msg = await sendSetWeight(23, 'bogus');
    expect(msg.type).toBe('error');
    expect(msg.command).toBe('set_weight');
    expect(String(msg.message)).toContain('Invalid weight profile');
  });

  it('relays an older daemon command-less combined-profile refusal so the Companion shows it', async () => {
    const daemonWss = new WebSocketServer({ port: 0 });
    const daemonPort = (daemonWss.address() as { port: number }).port;
    const daemonSockets = new Set<WebSocket>();
    daemonWss.on('connection', (sock) => {
      daemonSockets.add(sock);
      // Report fresh disengaged telemetry so server-app forwards set_weight to this daemon.
      sock.send(
        JSON.stringify({
          type: 'telemetry',
          weight_enabled: false,
          target_weight_lb: 45,
          applied_resistance_lb: 0,
          profile_mode: 'standard',
          modifier_pct: 0,
          rep_count: 0,
          accessory: 'HANDLES',
          link_lost: false,
        })
      );
      sock.on('message', (raw) => {
        const cmd = JSON.parse(raw.toString()) as Record<string, unknown>;
        if (cmd.type === 'set_weight' && cmd.profile === 'chains+burnout') {
          // Simulate an older daemon lacking combined-mode support: ValueError without a `command` field.
          sock.send(JSON.stringify({ type: 'error', message: 'Unsupported resistance profile: chains+burnout' }));
        }
      });
    });

    const wiredSrv = await createSwonalServer({
      port: 0,
      connectDaemonWs: true,
      daemonWsUrl: `ws://127.0.0.1:${daemonPort}/ws`,
    });
    try {
      const client = new WebSocket(`ws://127.0.0.1:${wiredSrv.port}/ws`);
      let ready = false;
      const errorReply = new Promise<Record<string, unknown>>((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('Timed out waiting for daemon refusal')), 5000);
        client.on('message', (raw) => {
          const msg = JSON.parse(raw.toString()) as Record<string, unknown>;
          if (msg.type === 'telemetry' && msg.snapshot !== true) {
            ready = true;
          }
          if (msg.type === 'error') {
            clearTimeout(timer);
            resolve(msg);
          }
        });
      });
      await new Promise<void>((resolve) => client.on('open', () => resolve()));
      while (!ready) await new Promise((r) => setTimeout(r, 15));
      client.send(
        JSON.stringify({
          type: 'set_weight',
          weight_lb: 50,
          profile: 'chains+burnout',
          modifier_pct: 40,
          require_disengaged: true,
        })
      );
      const err = await errorReply;
      expect(refusalNotice(err, true)).toBe('Unsupported resistance profile: chains+burnout');
      client.close();
    } finally {
      await wiredSrv.close();
      for (const s of daemonSockets) s.close();
      await new Promise<void>((resolve) => daemonWss.close(() => resolve()));
    }
  });
});
