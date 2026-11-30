import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import WebSocket from 'ws';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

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

  it('refuses an unknown profile', async () => {
    const msg = await sendSetWeight(23, 'bogus');
    expect(msg.type).toBe('error');
    expect(String(msg.message)).toContain('Invalid weight profile');
  });
});
