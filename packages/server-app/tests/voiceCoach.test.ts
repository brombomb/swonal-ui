import fs from 'fs';
import os from 'os';
import path from 'path';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { aiCoachService } from '../src/server/services/aiCoach';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';
import { noteDaemonHealth } from '../src/server/utils/units';

describe('Hands-Free AirPods Voice Agent & Audio Coaching Commands', () => {
  let settingsFile: string;
  let srv: SwonalServerHandle;

  beforeAll(async () => {
    settingsFile = path.join(os.tmpdir(), `swonal-voice-coach-${Date.now()}.json`);
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();
    aiCoachService.reloadFromSettings();
    aiCoachService.setConfig({ provider: 'local' });

    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
  });

  afterAll(async () => {
    await srv.close();
    await prisma.$disconnect();
    delete process.env.SWONAL_SETTINGS_FILE;
    invalidateRuntimeSettingsCache();
    aiCoachService.reloadFromSettings();
    try {
      fs.unlinkSync(settingsFile);
    } catch {
      // ignore cleanup error
    }
  });

  it('detects weight delta commands with digits ("add 5 pounds", "drop 10 lbs", "plus 5", "minus 5")', async () => {
    const add5 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'add 5 pounds',
      currentWeightLb: 45,
    });
    expect(add5.suggestedAction).toEqual({
      type: 'set_weight_delta',
      deltaLb: 5,
      label: 'Add +5 lb',
    });
    expect(add5.reply).toContain('50');

    const inc10 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'increase weight by 10',
      currentWeightLb: 50,
    });
    expect(inc10.suggestedAction?.type).toBe('set_weight_delta');
    expect(inc10.suggestedAction?.deltaLb).toBe(10);

    const drop5 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'drop 5 pounds',
      currentWeightLb: 50,
    });
    expect(drop5.suggestedAction).toEqual({
      type: 'set_weight_delta',
      deltaLb: -5,
      label: 'Drop -5 lb',
    });

    const minus10 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'decrease weight by 10',
      currentWeightLb: 60,
    });
    expect(minus10.suggestedAction?.type).toBe('set_weight_delta');
    expect(minus10.suggestedAction?.deltaLb).toBe(-10);

    // Small relative deltas (<5 lb) must NOT be clamped up to the 5 lb absolute floor
    const add1 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'add 1 pound',
      currentWeightLb: 50,
    });
    expect(add1.suggestedAction?.deltaLb).toBe(1);

    const drop25 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'drop 2.5 lb',
      currentWeightLb: 50,
    });
    expect(drop25.suggestedAction?.deltaLb).toBe(-2.5);
  });

  it('detects weight delta commands with spoken number words ("add five pounds", "drop ten pounds", "bump fifteen")', async () => {
    const addFive = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'add five pounds',
      currentWeightLb: 45,
    });
    expect(addFive.suggestedAction?.type).toBe('set_weight_delta');
    expect(addFive.suggestedAction?.deltaLb).toBe(5);

    const dropTen = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'drop ten pounds',
      currentWeightLb: 65,
    });
    expect(dropTen.suggestedAction?.type).toBe('set_weight_delta');
    expect(dropTen.suggestedAction?.deltaLb).toBe(-10);

    const heavierTwenty = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'heavier by twenty',
      currentWeightLb: 45,
    });
    expect(heavierTwenty.suggestedAction?.type).toBe('set_weight_delta');
    expect(heavierTwenty.suggestedAction?.deltaLb).toBe(20);
  });

  it('detects absolute weight target commands ("set weight to 50 pounds", "make it forty five lbs")', async () => {
    const set50 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'set weight to 50 pounds',
      currentWeightLb: 35,
    });
    expect(set50.suggestedAction).toEqual({
      type: 'set_weight_target',
      targetLb: 50,
      label: 'Set Weight to 50 lb',
    });

    const make45 = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'make it forty five lbs',
      currentWeightLb: 35,
    });
    expect(make45.suggestedAction?.type).toBe('set_weight_target');
    expect(make45.suggestedAction?.targetLb).toBe(45);
  });

  it('detects all 5 dynamic workout mode voice commands (STANDARD, ECCENTRIC, CHAINS, SPOTTER, BURNOUT)', async () => {
    const cases: Array<{ prompt: string; expectedMode: string }> = [
      { prompt: 'switch to eccentric mode', expectedMode: 'ECCENTRIC' },
      { prompt: 'turn on chains', expectedMode: 'CHAINS' },
      { prompt: 'spotter mode', expectedMode: 'SPOTTER' },
      { prompt: 'switch to burnout mode', expectedMode: 'BURNOUT' },
      { prompt: 'normal mode', expectedMode: 'STANDARD' },
    ];

    for (const c of cases) {
      const res = await aiCoachService.ask({
        userId: DEFAULT_USERS.USER_ONE_ID,
        prompt: c.prompt,
      });
      expect(res.suggestedAction?.type).toBe('set_mode');
      expect(res.suggestedAction?.mode).toBe(c.expectedMode);
    }
  });

  it('detects next, previous, and named exercise selection commands', async () => {
    const nextRes = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'next exercise',
    });
    expect(nextRes.suggestedAction?.type).toBe('next_exercise');

    const prevRes = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'previous exercise',
    });
    expect(prevRes.suggestedAction?.type).toBe('prev_exercise');

    const selectRes = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'switch to Barbell Bicep Curl',
    });
    expect(selectRes.suggestedAction).toEqual({
      type: 'select_exercise',
      exerciseQuery: 'Barbell Bicep Curl',
      label: 'Switch to Barbell Bicep Curl',
    });

    const changeWorkoutRes = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'change workout to Lat Pulldown',
    });
    expect(changeWorkoutRes.suggestedAction?.type).toBe('select_exercise');
    expect(changeWorkoutRes.suggestedAction?.exerciseQuery).toBe('Lat Pulldown');
  });

  it('detects weight on/off, toggle weight, skip rest, and complete set commands', async () => {
    const weightOn = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'turn weight on',
    });
    expect(weightOn.suggestedAction).toEqual({
      type: 'set_weight_enabled',
      enabled: true,
      label: 'Turn Weight On',
    });

    const weightOff = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'rack weight',
    });
    expect(weightOff.suggestedAction).toEqual({
      type: 'set_weight_enabled',
      enabled: false,
      label: 'Turn Weight Off',
    });

    const toggle = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'toggle weight',
    });
    expect(toggle.suggestedAction?.type).toBe('toggle_weight');

    const skipRest = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'skip rest',
    });
    expect(skipRest.suggestedAction?.type).toBe('skip_rest');

    const completeSet = await aiCoachService.ask({
      userId: DEFAULT_USERS.USER_ONE_ID,
      prompt: 'complete set',
    });
    expect(completeSet.suggestedAction?.type).toBe('complete_set');
  });

  describe('Smart Bar moves (barTotal: spoken weights are bar totals, actions stay per arm)', () => {
    const ask = (prompt: string, barTotal?: boolean, currentWeightLb = 20) =>
      aiCoachService.ask({ userId: DEFAULT_USERS.USER_ONE_ID, prompt, currentWeightLb, barTotal });

    it('halves a spoken step, labels and replies in totals', async () => {
      const add = await ask('add 10 pounds', true);
      expect(add.suggestedAction).toEqual({ type: 'set_weight_delta', deltaLb: 5, label: 'Add +10 lb total' });
      expect(add.reply).toBe('Adding 10 LB total. Target is now 50 LB total.');
      expect(add.barTotal).toBe(true);
      const drop = await ask('drop 5', true);
      expect(drop.suggestedAction).toEqual({ type: 'set_weight_delta', deltaLb: -2.5, label: 'Drop -5 lb total' });
    });

    it('rounds an odd or fractional total down, never up', async () => {
      expect((await ask('add 3', true)).suggestedAction?.deltaLb).toBe(1.5);
      expect((await ask('add 5.5', true)).suggestedAction?.deltaLb).toBe(2.5);
      expect((await ask('set weight to 41', true)).suggestedAction?.targetLb).toBe(20.5);
      expect((await ask('set weight to 41.9', true)).suggestedAction?.targetLb).toBe(20.5);
      // 20 kg = 44.09 lb: 44 lb total, 22 per arm.
      expect((await ask('set weight to 20 kg', true)).suggestedAction?.targetLb).toBe(22);
    });

    it('caps a spoken step at 20 lb total before halving (at most 10 lb per arm)', async () => {
      const add = await ask('add 50 pounds', true);
      expect(add.suggestedAction).toMatchObject({ deltaLb: 10, label: 'Add +20 lb total' });
      expect((await ask('drop 30', true)).suggestedAction?.deltaLb).toBe(-10);
      // 10 kg = 22 lb, capped to 20 lb total.
      expect((await ask('add 10 kg', true)).suggestedAction?.deltaLb).toBe(10);
    });

    it('takes a target as a total, kept within 5-100 lb per arm (200 lb total on a V1)', async () => {
      const set = await ask('set weight to 80', true);
      expect(set.suggestedAction).toEqual({ type: 'set_weight_target', targetLb: 40, label: 'Set Weight to 80 lb total' });
      expect(set.reply).toBe('Setting target weight to 80 LB total.');
      expect((await ask('set weight to 500', true)).suggestedAction?.targetLb).toBe(100);
      expect((await ask('set weight to 300', true)).suggestedAction).toMatchObject({
        targetLb: 100,
        label: 'Set Weight to 200 lb total',
      });
      expect((await ask('set weight to 6', true)).suggestedAction?.targetLb).toBe(5);
      // Without barTotal the per-arm range is as before.
      expect((await ask('set weight to 150')).suggestedAction?.targetLb).toBe(150);
    });

    it('never sends more per arm than half the spoken total, nor over 100 per arm', async () => {
      for (let total = 10; total <= 400; total += 0.5) {
        const target = (await ask(`set weight to ${total}`, true)).suggestedAction?.targetLb as number;
        expect(target * 2, `${total}`).toBeLessThanOrEqual(Math.max(total, 10));
        expect(target, `${total}`).toBeLessThanOrEqual(100);
      }
    });

    it('a step near the bar\'s top replies with the top, never past 200 lb total', async () => {
      // 196 total + 10: the reply's target stops at 200 total (the tap, on the kiosk or web, is held there too).
      expect((await ask('add 10 pounds', true, 98)).reply).toBe('Adding 10 LB total. Target is now 200 LB total.');
      // Without barTotal: 98 + 10 per arm, as before.
      expect((await ask('add 10 pounds', false, 98)).reply).toBe('Adding 10 LB. Target is now 108 LB.');
    });

    it('follows the machine\'s per-cable top: 250 lb total on a Tonal 2', async () => {
      noteDaemonHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125 });
      try {
        expect((await ask('add 10 pounds', true, 123)).reply).toBe('Adding 10 LB total. Target is now 250 LB total.');
        expect((await ask('set weight to 400', true)).suggestedAction?.targetLb).toBe(125);
      } finally {
        noteDaemonHealth(null);
      }
      // Back on a Tonal 1's 100 lb per cable: 200 total.
      expect((await ask('set weight to 400', true)).suggestedAction?.targetLb).toBe(100);
    });

    it('is exactly the old behaviour without barTotal (or with false)', async () => {
      for (const barTotal of [undefined, false]) {
        const add = await ask('add 10 pounds', barTotal);
        expect(add.suggestedAction).toEqual({ type: 'set_weight_delta', deltaLb: 10, label: 'Add +10 lb' });
        expect(add.reply).toBe('Adding 10 LB. Target is now 30 LB.');
        expect(add).not.toHaveProperty('barTotal');
        const set = await ask('set weight to 80', barTotal);
        expect(set.suggestedAction).toEqual({ type: 'set_weight_target', targetLb: 80, label: 'Set Weight to 80 lb' });
      }
    });

    it('tells an AI provider the bar total and the per-arm weight', async () => {
      const contexts: string[] = [];
      const spy = vi
        .spyOn(aiCoachService as unknown as { callExternalProvider: (...a: string[]) => Promise<unknown> }, 'callExternalProvider')
        .mockImplementation(async (_system: string, context: string) => {
          contexts.push(context);
          return { reply: 'ok' };
        });
      try {
        aiCoachService.setConfig({ provider: 'openai', apiKey: 'test-key' });
        await ask('how heavy is this?', true, 20);
        await ask('how heavy is this?', undefined, 20);
      } finally {
        spy.mockRestore();
        aiCoachService.setConfig({ provider: 'local', clearApiKey: true });
      }
      expect(contexts[0]).toContain('Current target weight: 40 LB total on the bar (20 LB per arm).');
      expect(contexts[1]).toContain('Current target weight: 20 LB.');
      expect(contexts[1]).not.toContain('total');
    });

    it('accepts barTotal on POST /api/coach/ask and echoes it', async () => {
      const post = (body: Record<string, unknown>) =>
        fetch(`http://127.0.0.1:${srv.port}/api/coach/ask`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID, currentWeightLb: 20, ...body }),
        });
      const bar = await post({ prompt: 'add 10 pounds', barTotal: true });
      expect(bar.status).toBe(200);
      const barBody = (await bar.json()) as { suggestedAction: { deltaLb: number }; barTotal?: boolean };
      expect(barBody.suggestedAction.deltaLb).toBe(5);
      expect(barBody.barTotal).toBe(true);
      const plain = await post({ prompt: 'add 10 pounds' });
      const plainBody = (await plain.json()) as { suggestedAction: { deltaLb: number }; barTotal?: boolean };
      expect(plainBody.suggestedAction.deltaLb).toBe(10);
      expect(plainBody.barTotal).toBeUndefined();
      // Not a boolean: refused, not read as true.
      expect((await post({ prompt: 'add 10 pounds', barTotal: 'yes' })).status).toBeGreaterThanOrEqual(400);
    });
  });
});
