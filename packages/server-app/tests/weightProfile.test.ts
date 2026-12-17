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
      expect(String(msg.message), profile).toContain('Invalid weight profile');
    }
  });

  it('refuses an unknown profile', async () => {
    const msg = await sendSetWeight(23, 'bogus');
    expect(msg.type).toBe('error');
    expect(String(msg.message)).toContain('Invalid weight profile');
  });
});
