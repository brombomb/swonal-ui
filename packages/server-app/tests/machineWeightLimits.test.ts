import fs from 'node:fs';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import {
  machineMaxFromHealth,
  machineMaxLb,
  nextWeightClampNotice,
  safeBaseWeightLb,
  setMachineMaxFromHealth,
  setWeightCommand,
  stepDisplayWeight,
  weightClampNotice,
} from '../src/client/src/utils/units';
import { executeCoachSuggestedAction, voiceDialRangeReply, type VoiceActionHandlers } from '../src/client/src/utils/voiceCommands';

// The motor's weight is per cable: a Tonal 1 takes at most 100 lb per cable, a Tonal 2 125 (stock's own ranges).
const TONAL2_HEALTH = {
  status: 'ok',
  maximum_resistance_lb: 125,
  machine_model: 'tonal2',
  machine_model_source: 'serial',
  model_max_per_cable_lb: 125,
  weight_is_per_cable: true,
};
const TONAL1_HEALTH = { ...TONAL2_HEALTH, maximum_resistance_lb: 100, machine_model: 'tonal1', model_max_per_cable_lb: 100 };
// A daemon from before model limits: its raw configured max, no model.
const OLD_DAEMON_HEALTH = { status: 'ok', mock_mode: false, maximum_resistance_lb: 200 };

afterEach(() => {
  setMachineMaxFromHealth({});
});

describe('machine max per cable (web client)', () => {
  it('starts at 100 lb, a Tonal 1, until a /health reply says otherwise', () => {
    expect(machineMaxLb()).toBe(100);
    expect(safeBaseWeightLb(150, 'standard', 0)).toBe(100);
    expect(setWeightCommand(150, 'standard', 0)).toEqual({ weight_lb: 100, modifier_pct: 0 });
    // Eccentric 60%: 100 x 1.6 = 160 per cable, so the base is 62.5 (62.5 x 1.6 = 100).
    expect(setWeightCommand(100, 'eccentric', 60)).toEqual({ weight_lb: 62.5, modifier_pct: 60 });
    expect(stepDisplayWeight(99, 5, 'LB')).toBe(100);
  });

  it("follows a Tonal 2's 125 lb", () => {
    expect(setMachineMaxFromHealth(TONAL2_HEALTH)).toBe(125);
    expect(machineMaxLb()).toBe(125);
    expect(setWeightCommand(150, 'standard', 0)).toEqual({ weight_lb: 125, modifier_pct: 0 });
    expect(setWeightCommand(100, 'eccentric', 60)).toEqual({ weight_lb: 78, modifier_pct: 60 });
    expect(stepDisplayWeight(124, 5, 'LB')).toBe(125);
    expect(setMachineMaxFromHealth(TONAL1_HEALTH)).toBe(100);
  });

  it('gives an older daemon that reports 200 lb and no model the Tonal 1 limit', () => {
    expect(setMachineMaxFromHealth(OLD_DAEMON_HEALTH)).toBe(100);
    expect(setWeightCommand(185, 'standard', 0)).toEqual({ weight_lb: 100, modifier_pct: 0 });
  });

  it('never goes above 125 lb, whatever a daemon reports', () => {
    expect(machineMaxFromHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 300 })).toBe(125);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 125 })).toBe(125);
    expect(setMachineMaxFromHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 300 })).toBe(125);
    expect(setWeightCommand(300, 'standard', 0).weight_lb).toBe(125);
  });

  it("keeps the owner's lower cap, and ignores values that aren't a weight", () => {
    expect(machineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: 60 })).toBe(60);
    expect(machineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: Number.NaN })).toBe(125);
    expect(machineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: '60' })).toBe(125);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: '125' })).toBe(100);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 0, model_max_per_cable_lb: -1 })).toBe(100);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 2 })).toBe(100);
    expect(machineMaxFromHealth({ status: 'offline', detail: 'Daemon unreachable' })).toBe(100);
    expect(machineMaxFromHealth(null)).toBe(100);
    // A Tonal 2 that goes offline drops back to the safe fallback.
    setMachineMaxFromHealth(TONAL2_HEALTH);
    expect(setMachineMaxFromHealth({ status: 'offline' })).toBe(100);
    // A failed poll never raises an owner's lower cap.
    setMachineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: 40 });
    expect(setMachineMaxFromHealth(null)).toBe(40);
    expect(setMachineMaxFromHealth({ status: 'offline' })).toBe(40);
    expect(setMachineMaxFromHealth(TONAL2_HEALTH)).toBe(125);
  });

  it('says nothing when the kg the lifter sees did not change', () => {
    // 45.5 KG stored as 100.5 lb goes out at 100 lb on a Tonal 1: both read 45.5 KG.
    expect(weightClampNotice(100.5, 'standard', 0, 'KG', 100)).toBeNull();
    expect(weightClampNotice(150, 'standard', 0, 'KG', 100)).toBe('68 KG is over the 45.5 KG per cable limit. Set to 45.5 KG.');
  });

  it("voice targets and the dial's range reply stop at the machine's top", () => {
    const sent: number[] = [];
    const h: VoiceActionHandlers = {
      currentWeightLb: 95,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: (lb: number) => {
        sent.push(lb);
      },
      setWeightEnabled: () => {},
      setWeightMode: () => {},
      startRest: () => {},
      logSet: () => {},
    } as unknown as VoiceActionHandlers;
    executeCoachSuggestedAction({ type: 'set_weight_target', targetLb: 185, label: '' }, h);
    executeCoachSuggestedAction({ type: 'set_weight_delta', deltaLb: 20, label: '' }, h);
    expect(sent).toEqual([100, 100]);
    expect(voiceDialRangeReply('LB', 'eccentric', 60)).toBe('The dial allows 5–62.5 lb now. Ask the Coach again.');
  });
});

describe('weightClampNotice (the web client says when a weight is lowered)', () => {
  it('says a weight over the machine was set to its top', () => {
    expect(weightClampNotice(185, 'standard', 0, 'LB')).toBe(
      "185 LB is over the 100 LB per cable limit. Set to 100 LB."
    );
    expect(weightClampNotice(185, 'standard', 0, 'KG')).toBe(
      "84 KG is over the 45.5 KG per cable limit. Set to 45.5 KG."
    );
  });

  it("says a mode's extra lowered the base to keep the peak within the top", () => {
    expect(weightClampNotice(100, 'eccentric', 60, 'LB')).toBe(
      'Eccentric adds 60%, so the weight is 62.5 LB to keep the peak within 100 LB per cable.'
    );
    // Asked above the top in a mode that adds load: the base is lowered further than the top, so the mode is named.
    expect(weightClampNotice(185, 'chains+spotter', 100, 'LB')).toBe(
      'Chains adds 100%, so the weight is 50 LB to keep the peak within 100 LB per cable.'
    );
  });

  it('says nothing when the weight goes out as asked', () => {
    expect(weightClampNotice(100, 'standard', 0, 'LB')).toBeNull();
    expect(weightClampNotice(62.5, 'eccentric', 60, 'LB')).toBeNull();
    expect(weightClampNotice(2, 'standard', 0, 'LB')).toBeNull();
    setMachineMaxFromHealth(TONAL2_HEALTH);
    expect(weightClampNotice(120, 'standard', 0, 'LB')).toBeNull();
  });

  it('is told once per asked/sent pair, and again after a load that went out as asked', () => {
    const first = nextWeightClampNotice(null, 185, 'standard', 0, 'LB');
    expect(first.notice).toBe("185 LB is over the 100 LB per cable limit. Set to 100 LB.");
    const again = nextWeightClampNotice(first.key, 185, 'standard', 0, 'LB');
    expect(again).toEqual({ key: first.key, notice: null });
    const other = nextWeightClampNotice(again.key, 150, 'standard', 0, 'LB');
    expect(other.notice).toBe("150 LB is over the 100 LB per cable limit. Set to 100 LB.");
    const asAsked = nextWeightClampNotice(other.key, 80, 'standard', 0, 'LB');
    expect(asAsked).toEqual({ key: null, notice: null });
    expect(nextWeightClampNotice(asAsked.key, 150, 'standard', 0, 'LB').notice).not.toBeNull();
  });
});

describe('server: the motor top for its own loads (Work-In rotation)', () => {
  it('follows the daemon /health it passes on, 100 lb until one arrives, never above 125', async () => {
    const server = await import('../src/server/utils/units');
    try {
      expect(server.motorMaxPerCableLb()).toBe(100);
      // 150 lb Standard and 100 lb at Eccentric +60 % on a Tonal 1
      expect(server.safeBaseWeightLb(150, 'standard', 0)).toBe(100);
      expect(server.safeBaseWeightLb(100, 'eccentric', 60)).toBe(62.5);
      expect(
        server.noteDaemonHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125, machine_model: 'tonal2' })
      ).toBe(125);
      expect(server.safeBaseWeightLb(150, 'standard', 0)).toBe(125);
      // An older daemon (200, no model): a Tonal 1's 100
      expect(server.noteDaemonHealth({ maximum_resistance_lb: 200 })).toBe(100);
      // Bogus values are held at 125
      expect(server.noteDaemonHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 300 })).toBe(125);
      // Unreachable: back to 100 at most, never up (an owner's 40 lb cap stays)
      expect(server.noteDaemonHealth(null)).toBe(100);
      server.noteDaemonHealth({ maximum_resistance_lb: 40, model_max_per_cable_lb: 100 });
      expect(server.noteDaemonHealth(null)).toBe(40);
    } finally {
      server.noteDaemonHealth({});
    }
  });

  it('the /api/daemon/health proxy feeds it', () => {
    const src = fs.readFileSync(path.join(__dirname, '../src/server/routes/daemonRoutes.ts'), 'utf8');
    expect(src).toContain("noteDaemonHealth(out.status === 200 ? out.data : null)");
  });
});
